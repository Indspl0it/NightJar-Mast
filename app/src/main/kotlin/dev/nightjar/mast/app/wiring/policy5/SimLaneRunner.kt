package dev.nightjar.mast.app.wiring.policy5

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.lockdown.session.LockdownRunner
import dev.nightjar.mast.policy.reconcile.diff.ExecutionResult
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.diff.SkipReason
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileRunner
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The one way into the reconciler for every SIM lane: the scheduler passes and the Lockdown runs.
 *
 * - One lock per SIM: a scheduler pass and a Lockdown run of the same SIM never overlap. Passes of
 *   different SIMs still run side by side.
 * - A pass runs only when [mayPlan] allows the SIM. A SIM slot without a bound card, a card that
 *   changes now, or a card that is not the bound card gets no pass and so no plan. A Lockdown run
 *   for such a SIM gives an empty report: its items then show "no result yet", never "applied".
 * - [mayPlan] is asked again inside the lock, so a card change that comes while the pass waits for
 *   the lock still stops the pass.
 *
 * @param reconcile One reconcile pass. The app gives the diff reconciler. It never throws, except
 *   for cancellation.
 * @param mayPlan True when a pass of the SIM may plan now.
 */
class SimLaneRunner(
    private val reconcile: suspend (SimSlot, Set<TriggerCause>) -> RunReport,
    private val mayPlan: (SimSlot) -> Boolean,
) : ReconcileRunner, LockdownRunner {
    private val locks = HashMap<SimSlot, Mutex>()

    // Guarded by locks: the SIMs whose "not planned" line is logged since their last pass. A burst of requests
    // while a SIM is not settled gives one line, not one line per request.
    private val notPlannedLogged = HashSet<SimSlot>()

    /** A scheduler pass. A SIM that may not plan now is skipped; its next trigger starts a pass. */
    override suspend fun run(sim: SimSlot, causes: Set<TriggerCause>) {
        runGated(sim, causes)
    }

    /** A Lockdown run: one pass now, in the lane of [sim], with its report. */
    override suspend fun run(sim: SimSlot): RunReport =
        runGated(sim, setOf(TriggerCause.TRIGGER)) ?: emptyReport(sim)

    /** The number of SIM locks. For tests: it never grows past the SIMs that may plan. */
    fun lockCount(): Int = synchronized(locks) { locks.size }

    private suspend fun runGated(sim: SimSlot, causes: Set<TriggerCause>): RunReport? {
        if (causes.isEmpty()) return null
        if (!allowed(sim)) {
            notPlanned(sim, causes)
            return null
        }
        return lockOf(sim).withLock {
            if (!allowed(sim)) {
                notPlanned(sim, causes)
                null
            } else {
                synchronized(locks) { notPlannedLogged.remove(sim) }
                reconcile(sim, causes).also { logLine(summary(it, causes)) }
            }
        }
    }

    /** Logs the first request that a SIM which is not settled gets; later ones until its next pass log nothing. */
    private fun notPlanned(sim: SimSlot, causes: Set<TriggerCause>) {
        if (synchronized(locks) { notPlannedLogged.add(sim) }) {
            logLine("slot=${slotText(sim)} causes=${causesText(causes)} not planned: SIM not settled")
        }
    }

    private fun allowed(sim: SimSlot): Boolean = try {
        mayPlan(sim)
    } catch (_: RuntimeException) {
        // A gate that cannot answer never allows a plan.
        false
    }

    private fun lockOf(sim: SimSlot): Mutex = synchronized(locks) { locks.getOrPut(sim) { Mutex() } }

    companion object {
        /** The logcat tag of the one line per reconcile run. */
        const val LOG_TAG: String = "NightJarReconcile"

        /** The report of a pass that did not run: nothing observed, nothing done. */
        fun emptyReport(sim: SimSlot): RunReport = RunReport(sim, emptyList(), emptyMap(), emptyMap(), emptyList())

        /**
         * One line for a run: the slot, the causes, each feature that was handed to the runtime with
         * its result (applied, failed, ...) and each feature that needed a change but was skipped,
         * with the reason. No identifier is in the line.
         */
        fun summary(report: RunReport, causes: Set<TriggerCause>): String {
            val handed = report.executed.entries.joinToString(",") { (id, result) -> "$id=${resultText(result)}" }
            val skipped = report.skipped.entries.joinToString(",") { (id, reason) ->
                val why = report.unavailable[id]
                if (reason == SkipReason.UNAVAILABLE && why != null) "$id=${reason.key}($why)" else "$id=${reason.key}"
            }
            return "slot=${slotText(report.sim)} causes=${causesText(causes)} checked=${report.observed.size} " +
                "executed=[$handed] skipped=[$skipped] no_action=[${report.unhandled.joinToString(",")}] " +
                "drifts=${report.drifts.size} user_change=${if (report.userChange) "yes" else "no"}"
        }

        private fun resultText(result: ExecutionResult): String = when (result) {
            ExecutionResult.Committed -> "applied"
            ExecutionResult.CommittedOldValueNotSaved -> "applied_old_value_not_saved"
            ExecutionResult.NoChange -> "no_change"
            is ExecutionResult.NotStarted -> "not_started:${result.reason}"
            is ExecutionResult.Aborted -> "aborted:${result.reason}"
            is ExecutionResult.Failed -> "failed:${result.reason}"
            is ExecutionResult.Reverted -> "reverted:${result.reason}"
        }

        private fun slotText(sim: SimSlot): String = if (sim.isDevice) "device" else sim.index.toString()

        private fun causesText(causes: Set<TriggerCause>): String = causes.map { it.key }.sorted().joinToString("+")

        private fun logLine(text: String) {
            try {
                NjLog.i(LOG_TAG, text)
            } catch (_: RuntimeException) {
                // Local unit tests have no Android log.
            }
        }
    }
}
