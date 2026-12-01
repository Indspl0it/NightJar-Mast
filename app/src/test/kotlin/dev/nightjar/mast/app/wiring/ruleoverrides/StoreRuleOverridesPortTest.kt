package dev.nightjar.mast.app.wiring.ruleoverrides

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.shields.FileOverridePersistence
import dev.nightjar.mast.policy.shields.ShieldOverrideStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class StoreRuleOverridesPortTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `the port shows the whole-phone overrides in wire text and follows changes`() = runTest {
        val persistence = FileOverridePersistence(File(folder.root, "overrides.json"), UnconfinedTestDispatcher())
        val store = ShieldOverrideStore(persistence)
        store.set(SimSlot.DEVICE, "volte_vowifi_kill", FeatureValue.Mode("vowifi_trusted_only"))
        store.set(SimSlot(0), "block_2g", FeatureValue.On)
        val port = StoreRuleOverridesPort(store)
        assertThat(port.overrides.first()).containsExactly("volte_vowifi_kill", "mode:vowifi_trusted_only")
        store.set(SimSlot.DEVICE, "lockdown_on_attack", FeatureValue.On)
        assertThat(port.overrides.first()).containsEntry("lockdown_on_attack", "on")
    }
}
