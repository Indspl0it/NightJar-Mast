package dev.nightjar.mast.hook.core

/**
 * The isolation wrapper around one [HookCallback]. The hook backend calls [before] and [after]
 * for every hooked call. Neither method ever throws.
 *
 * - Disabled or switched-off hook: pure pass-through, the callback does not run.
 * - Callback throws (also `Error`): the throwable is caught, counted and reported, staged changes
 *   are dropped, and the original method runs unmodified.
 * - Changes (arguments, results) apply only when the callback returned normally and the hook is
 *   still active.
 * - A callback that calls its own hooked method on the same thread gets pass-through for the
 *   inner call, so it cannot recurse without end.
 */
class SafeHook internal constructor(
    private val runtime: HookRuntime,
    internal val state: HookState,
    private val callback: HookCallback,
) {
    private val inside = ThreadLocal<Boolean>()

    /**
     * The argument array of the call whose BEFORE changes were committed on this thread, or null.
     * The backend gives a new frame object per phase, but the same live argument array, so the
     * array identity links the AFTER phase to its BEFORE phase. Only a committed skip can be
     * waiting, and a skipped call runs no nested call of the same hook, so one slot is enough.
     */
    private val committedArgs = ThreadLocal<Array<Any?>?>()

    /**
     * Like [committedArgs], but for a BEFORE that asked to hold the operation
     * ([HookCall.holdOperation]), whether or not the wrapper applied the skip. The callback must
     * get its AFTER phase in both cases, so it can settle the hold: the stock call that ran
     * because the hook was switched off in between must not stay unreported.
     */
    private val holdArgs = ThreadLocal<Array<Any?>?>()

    fun before(frame: HookFrame) = guard(HookPhase.BEFORE, frame)

    fun after(frame: HookFrame) = guard(HookPhase.AFTER, frame)

    private fun guard(phase: HookPhase, frame: HookFrame) {
        try {
            // A committed BEFORE change (a skipped original) must get its AFTER phase, even when the
            // hook was switched off in between, so the callback can finish what it started.
            val finishesCommit = phase == HookPhase.AFTER &&
                (committedArgs.get().let { it != null && it === frame.args } ||
                    holdArgs.get().let { it != null && it === frame.args })
            if (!runtime.isActive(state) && !finishesCommit) {
                if (phase == HookPhase.AFTER) {
                    committedArgs.set(null)
                    holdArgs.set(null)
                }
                return
            }
            if (inside.get() == true) return
            inside.set(true)
            try {
                runCallback(phase, frame)
            } finally {
                inside.set(false)
            }
        } catch (t: Throwable) {
            // Last line of defence: nothing may escape into the hooked process.
            runtime.onFailure(state, "wrapper", t)
        }
    }

    private fun runCallback(phase: HookPhase, frame: HookFrame) {
        val beforeCommitted = when (phase) {
            HookPhase.BEFORE -> {
                committedArgs.set(null)
                holdArgs.set(null)
                false
            }
            HookPhase.AFTER -> {
                val committed = committedArgs.get()
                committedArgs.set(null)
                holdArgs.set(null)
                committed != null && committed === frame.args
            }
        }
        val call = HookCall(frame, phase, beforeCommitted)
        try {
            when (phase) {
                HookPhase.BEFORE -> callback.before(call)
                HookPhase.AFTER -> callback.after(call)
            }
        } catch (t: Throwable) {
            runtime.onFailure(state, phase.name.lowercase(), t)
            return
        }
        if (phase == HookPhase.BEFORE && call.holdsOperation) holdArgs.set(frame.args)
        if (!call.hasChanges) return
        // A value of the wrong type is a plug-in bug: drop every staged change and count it,
        // so the original call runs unmodified.
        val mismatch = call.typeMismatch()
        if (mismatch != null) {
            runtime.onFailure(state, "${phase.name.lowercase()} change: $mismatch", RejectedHookChange(mismatch))
            return
        }
        if (runtime.isActive(state)) {
            call.commit()
            if (phase == HookPhase.BEFORE) committedArgs.set(frame.args)
        }
    }
}

/** A staged argument or result did not fit the hooked member's declared type. */
class RejectedHookChange(reason: String) : RuntimeException(reason)
