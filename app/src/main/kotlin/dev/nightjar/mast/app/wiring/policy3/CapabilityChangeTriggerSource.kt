package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/**
 * Asks for one reconcile pass each time the capability state of the phone changes: the install level,
 * or the availability of a capability. The backend probe ends some seconds after the app starts, after
 * the first passes ran. A change that the policy refused then, because the availability was not known
 * yet, runs on this event. Without it a start-up refusal could stay until the next unrelated event.
 *
 * The first value is the state at start: the pass at start covers it, so it asks for nothing. A burst
 * of changes during the probe gives at most two passes, because the scheduler joins requests that come
 * while a pass runs. Nothing here uses a timer.
 *
 * A change of the install levels always asks. A change of capability statuses asks only when a changed
 * capability is one that a skipped or held feature waits for ([waitedFor]): a change of another capability
 * cannot change the outcome of a pass. A change that also changes the policy asks through the desired state.
 * Each change logs the changed capability IDs on one debug line.
 *
 * @param state The capability state, as [contentOf] builds it. It emits again at each change; equal values ask
 *   for nothing. Another value asks at each change.
 * @param waitedFor The capability IDs that a skipped or held feature waits for now, or null when every
 *   capability counts. It only reads memory.
 */
class CapabilityChangeTriggerSource(
    private val state: Flow<Any>,
    private val waitedFor: () -> Set<String>? = { null },
) : ReconcileTriggerSource {
    override val name: String = "capability_change"

    override fun triggers(): Flow<ReconcileTrigger> = flow {
        var before: Any? = null
        var first = true
        state.distinctUntilChanged().collect { now ->
            val was = before
            before = now
            if (first) {
                // The pass at start covers the state at start.
                first = false
                return@collect
            }
            if (asks(was, now)) emit(ReconcileTrigger(TriggerCause.CAPABILITY_CHANGED))
        }
    }

    @Suppress("ReturnCount")
    private fun asks(was: Any?, now: Any): Boolean {
        val old = was as? Pair<*, *>
        val new = now as? Pair<*, *>
        val oldStatuses = old?.second as? Map<*, *>
        val newStatuses = new?.second as? Map<*, *>
        if (old == null || new == null || oldStatuses == null || newStatuses == null) return true
        if (old.first != new.first) {
            NjLog.d(TAG, "capability change: install levels ${new.first}; pass")
            return true
        }
        val changed = (oldStatuses.keys + newStatuses.keys)
            .filter { oldStatuses[it] != newStatuses[it] }
            .map(::idOf)
            .sorted()
        val waited = waitedFor()
        val asks = waited == null || changed.any { it in waited }
        NjLog.d(TAG, "capability change: ${changed.joinToString(",")}; ${if (asks) "pass" else "no pass, no feature waits"}")
        return asks
    }

    companion object {
        private const val TAG = "NightJarReconcile"

        private fun idOf(key: Any?): String = (key as? CapabilityId)?.value ?: key.toString()

        /**
         * The part of the capability state that a pass depends on: the install levels and the status of each
         * capability. Two probes with the same result give equal values, so a probe again asks for no pass.
         */
        fun contentOf(levels: Set<*>, statuses: Map<*, *>): Any = levels.toSet() to statuses.toMap()
    }
}
