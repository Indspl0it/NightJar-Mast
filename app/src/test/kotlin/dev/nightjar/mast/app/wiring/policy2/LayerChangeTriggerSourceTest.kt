package dev.nightjar.mast.app.wiring.policy2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.OverlayEnd
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LayerChangeTriggerSourceTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val changed = TriggerCause.DESIRED_STATE_CHANGED

    private val overlay =
        Overlay("attack-1", "attack", null, 0L, OverlayEnd.WhileTriggerActive, mapOf("block_2g" to FeatureValue.On))

    @Test
    fun theStartValueAsksForNothingAndEachChangeAsksForAPass() = runTest {
        val overrides = MutableStateFlow<Map<SimSlot, Map<String, FeatureValue>>>(emptyMap())
        val overlays = MutableStateFlow<List<Overlay>>(emptyList())
        val seen = mutableListOf<ReconcileTrigger>()
        backgroundScope.launch { LayerChangeTriggerSource(overrides, overlays).triggers().collect { seen += it } }
        runCurrent()
        assertThat(seen).isEmpty()

        overrides.value = mapOf(sim1 to mapOf("block_2g" to FeatureValue.On))
        runCurrent()
        overlays.value = listOf(overlay)
        runCurrent()
        overlays.value = emptyList()
        runCurrent()

        assertThat(seen).containsExactly(
            ReconcileTrigger(changed, sim1),
            // An overlay (place, time, attack) is a trigger, never a desired-state change of the user.
            ReconcileTrigger(TriggerCause.TRIGGER),
            ReconcileTrigger(TriggerCause.TRIGGER),
        ).inOrder()
    }

    @Test
    fun onlyChangedSimsArePassedAndADeviceChangeAsksForAll() {
        val before = mapOf(sim0 to mapOf("a" to FeatureValue.On), sim1 to mapOf("b" to FeatureValue.On))
        assertThat(LayerChangeTriggerSource.changes(before, before)).isEmpty()

        val oneSim = before + (sim0 to mapOf("a" to FeatureValue.Off))
        assertThat(LayerChangeTriggerSource.changes(before, oneSim)).containsExactly(ReconcileTrigger(changed, sim0))

        val removed = mapOf(sim0 to mapOf("a" to FeatureValue.On))
        assertThat(LayerChangeTriggerSource.changes(before, removed)).containsExactly(ReconcileTrigger(changed, sim1))

        val device = before + (SimSlot.DEVICE to mapOf("c" to FeatureValue.On))
        assertThat(LayerChangeTriggerSource.changes(before, device)).containsExactly(ReconcileTrigger(changed))

        // An empty map for a SIM is the same as no entry.
        assertThat(LayerChangeTriggerSource.changes(before, before + (SimSlot(2) to emptyMap()))).isEmpty()
    }
}
