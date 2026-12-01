package dev.nightjar.mast.hook.payload.ipc

import dev.nightjar.mast.hook.core.HookPlugin
import dev.nightjar.mast.hook.core.HookSwitches
import java.util.concurrent.atomic.AtomicLong

/** What the hook process does with a control call that passed the caller check and the input check. */
internal interface ControlHandler {
    fun onKillSwitches(allOff: Boolean, offHookIds: List<String>)

    fun onPolicySnapshot(snapshot: ByteArray)

    fun onRelease(confirmId: Long, allow: Boolean)

    /**
     * One command. [requestId] is greater than 0. [payload] may be null or too large; the
     * command router answers it as not valid. The default does nothing, so the app times out.
     */
    fun onCommand(requestId: Long, kind: Int, payload: ByteArray?) {}
}

/** The result of one control call. */
internal enum class ControlOutcome {
    APPLIED,

    /** The caller is not the trusted NightJar app. Nothing changed. */
    REJECTED_CALLER,

    /** The input broke a limit (null, too large, negative id). Nothing changed. */
    REJECTED_INPUT,

    /** The handler threw. The exception stayed inside the hook process. */
    FAILED,
}

/**
 * Checks every IHookControl call before it has an effect: first the caller UID and certificate
 * ([isAllowedCaller]), then the input limits. Never throws: a handler exception becomes
 * [ControlOutcome.FAILED].
 */
internal class ControlDispatcher(
    private val isAllowedCaller: (Int) -> Boolean,
    private val handler: ControlHandler,
) {
    private val rejectedCallers = AtomicLong()

    /** Calls refused because the caller was not trusted. */
    val rejectedCallerCount: Long get() = rejectedCallers.get()

    fun setKillSwitches(callingUid: Int, allOff: Boolean, offHookIds: Array<out String?>?): ControlOutcome =
        dispatch(callingUid) {
            // A null list from the binder means an empty list. Too many ids is a broken caller.
            val ids: Array<out String?> = offHookIds ?: emptyArray<String?>()
            if (ids.size > HookIpc.MAX_HOOK_IDS) return@dispatch ControlOutcome.REJECTED_INPUT
            // An id that breaks the id pattern can match no hook, so it is left out.
            val valid = ids.filterNotNull()
                .map { it.trim() }
                .filter { HookPlugin.ID_PATTERN.matches(it) }
                .distinct()
            handler.onKillSwitches(allOff, valid)
            ControlOutcome.APPLIED
        }

    fun setPolicySnapshot(callingUid: Int, snapshot: ByteArray?): ControlOutcome = dispatch(callingUid) {
        if (snapshot == null || snapshot.size > HookIpc.MAX_SNAPSHOT_BYTES) {
            return@dispatch ControlOutcome.REJECTED_INPUT
        }
        handler.onPolicySnapshot(snapshot.copyOf())
        ControlOutcome.APPLIED
    }

    fun release(callingUid: Int, confirmId: Long, allow: Boolean): ControlOutcome = dispatch(callingUid) {
        if (confirmId < 0) return@dispatch ControlOutcome.REJECTED_INPUT
        handler.onRelease(confirmId, allow)
        ControlOutcome.APPLIED
    }

    fun runCommand(callingUid: Int, requestId: Long, kind: Int, payload: ByteArray?): ControlOutcome =
        dispatch(callingUid) {
            // Without a valid id no answer can be matched, so nothing runs.
            if (requestId <= 0) return@dispatch ControlOutcome.REJECTED_INPUT
            handler.onCommand(requestId, kind, payload)
            ControlOutcome.APPLIED
        }

    private inline fun dispatch(callingUid: Int, apply: () -> ControlOutcome): ControlOutcome {
        val allowed = try {
            isAllowedCaller(callingUid)
        } catch (_: Throwable) {
            false
        }
        if (!allowed) {
            rejectedCallers.incrementAndGet()
            return ControlOutcome.REJECTED_CALLER
        }
        return try {
            apply()
        } catch (_: Throwable) {
            ControlOutcome.FAILED
        }
    }
}

/**
 * Optional receivers for control calls that other hook parts own. A part sets its receiver once
 * when it installs. Receivers must return fast and must not throw (a throw is caught).
 */
internal object ControlListeners {
    /** Receives kill switches. When null, [ProcessControlHandler] applies them to the hook switches. */
    @Volatile
    var killSwitches: ((allOff: Boolean, offHookIds: List<String>) -> Unit)? = null

    @Volatile
    var policySnapshot: ((ByteArray) -> Unit)? = null

    @Volatile
    var release: ((confirmId: Long, allow: Boolean) -> Unit)? = null
}

/** The [ControlHandler] of a hooked process: it updates the process-wide hook state. */
internal class ProcessControlHandler(
    private val switches: HookSwitches,
    private val listeners: ControlListeners = ControlListeners,
    private val commands: () -> HookCommandRouter = { HookCommands.router },
    private val snapshots: PolicySnapshotReceiver = PolicySnapshots.receiver,
) : ControlHandler {
    override fun onKillSwitches(allOff: Boolean, offHookIds: List<String>) {
        val receiver = listeners.killSwitches
        if (receiver != null) {
            receiver(allOff, offHookIds)
        } else {
            switches.setOffIds(offHookIds)
            switches.setAllOff(allOff)
        }
    }

    /** A receiver that a hook part set replaces the default: the plug-in appliers ([PolicySnapshots]). */
    override fun onPolicySnapshot(snapshot: ByteArray) {
        val receiver = listeners.policySnapshot
        if (receiver != null) receiver(snapshot) else snapshots.receive(snapshot)
    }

    override fun onRelease(confirmId: Long, allow: Boolean) {
        listeners.release?.invoke(confirmId, allow)
    }

    override fun onCommand(requestId: Long, kind: Int, payload: ByteArray?) {
        commands().onCommand(requestId, kind, payload)
    }
}
