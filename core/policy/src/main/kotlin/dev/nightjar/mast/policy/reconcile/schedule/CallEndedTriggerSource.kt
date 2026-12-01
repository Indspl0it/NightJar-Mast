package dev.nightjar.mast.policy.reconcile.schedule

import dev.nightjar.mast.core.api.service.control.CallContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Asks for one pass of every SIM at each end of the last call. While a call is active the apply path
 * skips every change, so this pass lets the skipped changes land. It is the only thing that the
 * call rule adds to the reconciler: no queue, no timer, no wait.
 *
 * It follows the end events of the call context ([CallContext.ended]), not the latest state, so a
 * short call that a collector of the state could miss still gives its pass. A change from a call to
 * an emergency call, or back, is not an end. A start with no call asks for nothing.
 */
class CallEndedTriggerSource(private val calls: CallContext) : ReconcileTriggerSource {
    override val name: String = "call_ended"

    override fun triggers(): Flow<ReconcileTrigger> = calls.ended.map { ReconcileTrigger(TriggerCause.CALL_ENDED) }
}
