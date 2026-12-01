package dev.nightjar.mast.app.wiring.policy2

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

/**
 * Asks the reconciler for a pass when a shield override or a trigger overlay changes, because each
 * of them changes the desired state.
 *
 * - An override change asks for a pass of each SIM whose overrides changed. A change of the
 *   device-wide slot asks for a pass of every SIM.
 * - An overlay change (a place, time or attack rule) is a trigger, never a user change. It asks for a pass of every SIM. The scheduler joins close requests, so a burst
 *   gives at most two passes for each SIM.
 * - The current value when collection starts asks for nothing: the boot source covers the start.
 *
 * @param overrides The overrides of every SIM, as the override store keeps them.
 * @param overlays The effective overlays of the trigger runtime.
 */
class LayerChangeTriggerSource(
    private val overrides: Flow<Map<SimSlot, Map<String, FeatureValue>>>,
    private val overlays: Flow<List<Overlay>>,
) : ReconcileTriggerSource {
    override val name: String = NAME

    override fun triggers(): Flow<ReconcileTrigger> = merge(overrideTriggers(), overlayTriggers())

    private fun overrideTriggers(): Flow<ReconcileTrigger> = flow {
        var previous: Map<SimSlot, Map<String, FeatureValue>>? = null
        overrides.distinctUntilChanged().collect { current ->
            val before = previous
            previous = current
            if (before == null) return@collect
            for (trigger in changes(before, current)) emit(trigger)
        }
    }

    private fun overlayTriggers(): Flow<ReconcileTrigger> =
        overlays.distinctUntilChanged().drop(1).map { ReconcileTrigger(TriggerCause.TRIGGER) }

    companion object {
        const val NAME: String = "policy_layers"

        /** The requests for a change from [before] to [after]: one for all SIMs, or one per changed SIM. */
        fun changes(
            before: Map<SimSlot, Map<String, FeatureValue>>,
            after: Map<SimSlot, Map<String, FeatureValue>>,
        ): List<ReconcileTrigger> {
            val changed = (before.keys + after.keys).filter { before[it].orEmpty() != after[it].orEmpty() }
            if (changed.isEmpty()) return emptyList()
            if (SimSlot.DEVICE in changed) return listOf(ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED))
            return changed.sortedBy { it.index }.map { ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, it) }
        }
    }
}
