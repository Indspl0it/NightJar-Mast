package dev.nightjar.mast.policy.lockdown.onattack

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.shields.OverrideMap
import dev.nightjar.mast.policy.shields.OverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AttackLockdownSwitchTest {
    private class MemoryOverrides : OverridePersistence {
        var stored: OverrideMap = emptyMap()

        override suspend fun load(): OverrideMap = stored

        override suspend fun save(overrides: OverrideMap) {
            stored = overrides
        }
    }

    @Test
    fun `the whole-phone value applies to each SIM and a SIM value wins`() = runTest {
        val store = ShieldOverrideStore(MemoryOverrides())
        val switch = AttackLockdownSwitch.fromOverrides(store)
        assertThat(switch.isOn(SimSlot(0))).isFalse()

        store.set(SimSlot.DEVICE, AttackLockdownSwitch.FEATURE_ID, FeatureValue.On)
        assertThat(switch.isOn(SimSlot(0))).isTrue()
        assertThat(switch.isOn(SimSlot(1))).isTrue()

        store.set(SimSlot(1), AttackLockdownSwitch.FEATURE_ID, FeatureValue.Off)
        assertThat(switch.isOn(SimSlot(0))).isTrue()
        assertThat(switch.isOn(SimSlot(1))).isFalse()

        store.set(SimSlot.DEVICE, AttackLockdownSwitch.FEATURE_ID, FeatureValue.Off)
        store.set(SimSlot(0), AttackLockdownSwitch.FEATURE_ID, FeatureValue.On)
        assertThat(switch.isOn(SimSlot(0))).isTrue()
    }
}
