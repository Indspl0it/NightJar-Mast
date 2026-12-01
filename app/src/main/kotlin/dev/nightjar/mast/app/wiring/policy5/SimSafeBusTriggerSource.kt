package dev.nightjar.mast.app.wiring.policy5

import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter

/**
 * The bus trigger source without its SIM change requests.
 *
 * A SIM change event can come before the SIM policy binder writes the new card's policy, so a
 * pass for it could plan the old card's settings for the new card. [SimBindingCoordinator] asks
 * for the SIM change pass after that write, so here the event starts nothing. The modem restart
 * and desired-state requests pass through unchanged.
 *
 * @param bus The bus trigger source.
 */
class SimSafeBusTriggerSource(private val bus: ReconcileTriggerSource) : ReconcileTriggerSource {
    override val name: String = bus.name

    override fun triggers(): Flow<ReconcileTrigger> = bus.triggers().filter { it.cause != TriggerCause.SIM_CHANGED }
}
