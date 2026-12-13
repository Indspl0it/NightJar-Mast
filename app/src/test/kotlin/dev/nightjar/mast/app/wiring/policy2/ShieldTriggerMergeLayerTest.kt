package dev.nightjar.mast.app.wiring.policy2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyMergeInputsSource
import dev.nightjar.mast.policy.merge.MergeInputs
import dev.nightjar.mast.policy.merge.PolicyMerge
import dev.nightjar.mast.policy.merge.Resolution
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.OverlayEnd
import dev.nightjar.mast.policy.model.Preset
import dev.nightjar.mast.policy.model.PresetEntry
import dev.nightjar.mast.policy.model.PresetSet
import dev.nightjar.mast.policy.shields.OverrideMap
import dev.nightjar.mast.policy.shields.OverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

class ShieldTriggerMergeLayerTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val now = 1_700_000_000_000L
    private val key = "block_2g"

    private class MemoryPersistence(var stored: OverrideMap = emptyMap(), var failLoad: Boolean = false) :
        OverridePersistence {
        override suspend fun load(): OverrideMap = if (failLoad) throw IOException("disk") else stored
        override suspend fun save(overrides: OverrideMap) {
            stored = overrides
        }
    }

    private fun entry(value: FeatureValue) = PresetEntry(
        key = key,
        value = value,
        capabilities = emptySet(),
        minInstallLevel = InstallLevel.L1,
    )

    private val presets = PresetSet(
        watch = Preset(Level.WATCH, listOf(entry(FeatureValue.Off))),
        guard = Preset(Level.GUARD, listOf(entry(FeatureValue.Off))),
        lockdown = Preset(Level.LOCKDOWN, listOf(entry(FeatureValue.On))),
    )

    private val base = PolicyMergeInputsSource {
        listOf(sim0, sim1).map { sim ->
            MergeInputs(
                sim = sim,
                level = Level.GUARD,
                installLevels = setOf(InstallLevel.L1),
                nowMs = now,
            )
        }
    }

    private var overlays: List<Overlay> = emptyList()

    private fun layer(store: ShieldOverrideStore) = ShieldTriggerMergeLayer(store) { overlays }.over(base)

    private suspend fun desired(source: PolicyMergeInputsSource, sim: SimSlot): Resolution {
        val inputs = source.inputs().single { it.sim == sim }
        return PolicyMerge.merge(presets, inputs).single { it.key == key }.resolution
    }

    @Test
    fun aShieldOverrideChangesTheDesiredStateAndItsRemovalRestoresIt() = runTest {
        val store = ShieldOverrideStore(MemoryPersistence())
        val source = layer(store)
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.Off))

        store.set(sim0, key, FeatureValue.On)
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.On))
        assertThat(desired(source, sim1)).isEqualTo(Resolution.Value(FeatureValue.Off))

        store.set(sim0, key, null)
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.Off))
    }

    @Test
    fun aDeviceWideOverrideAppliesToEverySimAndASimOverrideWins() = runTest {
        val store = ShieldOverrideStore(MemoryPersistence())
        val layer = ShieldTriggerMergeLayer(store) { overlays }
        store.set(SimSlot.DEVICE, key, FeatureValue.On)
        store.set(sim1, key, FeatureValue.Off)

        assertThat(layer.overridesFor(sim0)).containsExactly(key, FeatureValue.On)
        assertThat(layer.overridesFor(sim1)).containsExactly(key, FeatureValue.Off)
        assertThat(layer.overridesFor(SimSlot.DEVICE)).containsExactly(key, FeatureValue.On)
    }

    @Test
    fun aLeftoverSimOverrideOfAWholePhoneFeatureNeverHidesTheDeviceValue() = runTest {
        // The mode sets the whole-phone feature on the device slot; an old SIM entry of it stays in the
        // store. Before the fix the SIM entry won, so the mode value never reached the desired state.
        val store = ShieldOverrideStore(MemoryPersistence())
        store.set(sim0, key, FeatureValue.Off)
        store.set(sim1, key, FeatureValue.Off)
        store.set(SimSlot.DEVICE, key, FeatureValue.On)
        val layer = ShieldTriggerMergeLayer(store, { setOf(key) }) { overlays }

        assertThat(layer.overridesFor(sim0, setOf(key))).containsExactly(key, FeatureValue.On)
        assertThat(layer.overridesFor(sim1, setOf(key))).containsExactly(key, FeatureValue.On)
        assertThat(desired(layer.over(base), sim0)).isEqualTo(Resolution.Value(FeatureValue.On))
        assertThat(desired(layer.over(base), sim1)).isEqualTo(Resolution.Value(FeatureValue.On))
        // A per-SIM feature keeps the SIM entry.
        assertThat(layer.overridesFor(sim1, emptySet())).containsExactly(key, FeatureValue.Off)
    }

    @Test
    fun storedOverridesAreReadBeforeTheFirstMerge() = runTest {
        val store = ShieldOverrideStore(MemoryPersistence(mapOf(sim1 to mapOf(key to FeatureValue.On))))
        assertThat(desired(layer(store), sim1)).isEqualTo(Resolution.Value(FeatureValue.On))
    }

    @Test
    fun anUnreadableOverrideFileLeavesTheLevelInForce() = runTest {
        val store = ShieldOverrideStore(MemoryPersistence(failLoad = true))
        assertThat(desired(layer(store), sim0)).isEqualTo(Resolution.Value(FeatureValue.Off))
    }

    @Test
    fun anActiveTriggerOverlayChangesTheDesiredStateAndItsEndRestoresIt() = runTest {
        val source = layer(ShieldOverrideStore(MemoryPersistence()))
        overlays = listOf(
            Overlay(
                id = "attack-1",
                sourceTrigger = "attack",
                sim = null,
                startMs = now - 1_000,
                end = OverlayEnd.WhileTriggerActive,
                values = mapOf(key to FeatureValue.On),
            ),
        )
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.On))
        assertThat(desired(source, sim1)).isEqualTo(Resolution.Value(FeatureValue.On))

        overlays = emptyList()
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.Off))
    }

    @Test
    fun anOverlayOfAnotherSimDoesNotChangeThisSim() = runTest {
        val source = layer(ShieldOverrideStore(MemoryPersistence()))
        overlays = listOf(
            Overlay(
                id = "attack-1",
                sourceTrigger = "attack",
                sim = sim1,
                startMs = now - 1_000,
                end = OverlayEnd.WhileTriggerActive,
                values = mapOf(key to FeatureValue.On),
            ),
        )
        assertThat(desired(source, sim0)).isEqualTo(Resolution.Value(FeatureValue.Off))
        assertThat(desired(source, sim1)).isEqualTo(Resolution.Value(FeatureValue.On))
    }
}
