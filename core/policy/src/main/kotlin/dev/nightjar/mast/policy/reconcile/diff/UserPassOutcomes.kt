package dev.nightjar.mast.policy.reconcile.diff

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the radio got from the last pass for a change of the user. */
enum class PassOutcome {
    /** Every change of the pass is applied, or the radio already had the values. */
    APPLIED,

    /** At least one change did not reach the radio: it failed, or a check refused it. */
    FAILED,

    /** A call is active. The change runs when the call ends. */
    WAITING_FOR_CALL,
}

/**
 * The outcome of the last reconcile pass that carried a change of the user (a level change).
 *
 * The level is stored first and applied after. This holder tells the screen what the pass did, so
 * the screen shows what was applied and not only what the user chose.
 *
 * - [begin] clears the outcome when the user makes a change: the earlier outcome says nothing about
 *   the new change.
 * - [record] takes each report of a pass. Only a pass with a change of the user counts. A pass for
 *   a SIM that waits for a call to end also counts, so the end of the call shows the real result.
 * - [outcome] is the worst result of the SIMs recorded since [begin]: failed, then waiting, then
 *   applied. It is null until a pass reports.
 *
 * It holds no timer and starts no work: each report is an event.
 */
@Singleton
class UserPassOutcomes @Inject constructor() {
    private val lock = Any()
    private val bySim = HashMap<SimSlot, PassOutcome>()
    private val state = MutableStateFlow<PassOutcome?>(null)

    /** The outcome of the last pass of the user's change, or null when no pass has reported yet. */
    val outcome: StateFlow<PassOutcome?> = state.asStateFlow()

    /** The user made a change. The earlier outcome no longer applies. */
    fun begin() {
        synchronized(lock) {
            bySim.clear()
            state.value = null
        }
    }

    /** Takes the report of one pass. */
    fun record(report: RunReport) {
        synchronized(lock) {
            val waiting = bySim[report.sim] == PassOutcome.WAITING_FOR_CALL
            if (!report.userChange && !waiting) return
            val result = classify(report)
            bySim[report.sim] = result
            val worst = bySim.values.maxByOrNull { rank(it) }
            if (worst != state.value) {
                NjLog.i(TAG, "user pass outcome: sim=${report.sim.index} result=${result.name.lowercase()} shown=${worst?.name?.lowercase()}")
            }
            state.value = worst
        }
    }

    companion object {
        private const val TAG: String = "NjPolicy"

        /** Refusal causes that mean the phone cannot do the feature. They are not a failed change. */
        private val UNSUPPORTED_CAUSES: Set<RefusalCause> = setOf(
            RefusalCause.CAPABILITY_MISSING,
            RefusalCause.UNSUPPORTED,
            RefusalCause.HOOK_NOT_LINKED,
            RefusalCause.NOT_PERMITTED,
        )

        private fun rank(outcome: PassOutcome): Int = when (outcome) {
            PassOutcome.APPLIED -> 0
            PassOutcome.WAITING_FOR_CALL -> 1
            PassOutcome.FAILED -> 2
        }

        /**
         * The outcome of one [report]. A change that failed or was reverted, or that this pass
         * refused for a cause that the phone can fix, is [PassOutcome.FAILED]. A change that a call
         * holds is [PassOutcome.WAITING_FOR_CALL]. A feature that the phone cannot do (no capability,
         * unsupported, hook not linked, not permitted), a refusal that an earlier pass stored, a hold
         * of the drift ledger and a pause do not count as a failure of the user's change.
         */
        fun classify(report: RunReport): PassOutcome {
            var failed = false
            var waiting = false
            for (result in report.executed.values) {
                when (result) {
                    ExecutionResult.Committed,
                    ExecutionResult.CommittedOldValueNotSaved,
                    ExecutionResult.NoChange,
                    -> Unit
                    is ExecutionResult.NotStarted ->
                        if (result.reason == CallContext.NO_CHANGE_DURING_CALL) waiting = true else failed = true
                    is ExecutionResult.Aborted -> if (result.cause !in UNSUPPORTED_CAUSES) failed = true
                    is ExecutionResult.Failed,
                    is ExecutionResult.Reverted,
                    -> failed = true
                }
            }
            for (reason in report.skipped.values) {
                when (reason) {
                    SkipReason.ERROR -> failed = true
                    // A stored refusal is not this pass's result. A refusal of this pass is in freshRefusals.
                    SkipReason.REFUSED,
                    SkipReason.PREFLIGHT,
                    SkipReason.NO_DESIRED,
                    SkipReason.NOT_ENCODED,
                    SkipReason.UNAVAILABLE,
                    SkipReason.DRIFT_HOLD,
                    SkipReason.PAUSED,
                    -> Unit
                }
            }
            if (report.freshRefusals.values.any { it !in UNSUPPORTED_CAUSES }) failed = true
            return when {
                failed -> PassOutcome.FAILED
                waiting -> PassOutcome.WAITING_FOR_CALL
                else -> PassOutcome.APPLIED
            }
        }
    }
}
