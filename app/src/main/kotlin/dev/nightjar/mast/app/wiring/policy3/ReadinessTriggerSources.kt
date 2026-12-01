package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/**
 * Asks for one reconcile pass when a part that every change needs becomes ready: the journal
 * resolver finished its first pass, or the bridge link came up again. A change that was refused
 * because the part was not ready runs then. Without this source, nothing would ask again after
 * the one pass at start.
 *
 * Each flow is a state, so a ready value that is already true when collection starts asks for
 * nothing: the pass at start covers it. Only the change to ready counts.
 *
 * @param name The name of the source, for logs.
 * @param ready True while the part is ready. It emits again at each change.
 * @param cause The cause of the pass.
 */
class ReadinessTriggerSource(
    override val name: String,
    private val ready: Flow<Boolean>,
    private val cause: TriggerCause = TriggerCause.CAPABILITY_CHANGED,
) : ReconcileTriggerSource {
    override fun triggers(): Flow<ReconcileTrigger> = flow {
        var was: Boolean? = null
        ready.distinctUntilChanged().collect { now ->
            val before = was
            was = now
            // The first value is the state at start. Only a change from not ready to ready asks.
            if (now && before == false) emit(ReconcileTrigger(cause))
        }
    }
}
