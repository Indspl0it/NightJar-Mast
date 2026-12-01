package dev.nightjar.mast.ui.protect.state.lsposed

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.protect.home.vm.ProtectViewModel
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class LsposedStateTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun descriptor(id: String, level: String, order: Int) = FeatureDescriptorYaml.decode(
        """
        id: $id
        kind: enforcement
        category: net_type_cipher_policy
        title: "@string/test_title"
        summary: "@string/test_summary"
        requires:
          all: [ctl.net_type.disable_2g]
          any: [sys.root]
        min_install_level: $level
        tiers: [T1]
        status: proven
        per_sim: false
        cost:
          text: "@string/test_cost"
          impact: coverage_loss
        revert:
          type: automatic
          text: "@string/test_revert"
        restart_required: false
        presets:
          watch: suggest
          guard: on_where_available
          lockdown: "on"
        shield:
          visible: true
          group: common
          order: $order
        action_ids: [$id]
        """.trimIndent(),
    )

    private val descriptors = listOf(descriptor("block_2g", "L1", 10), descriptor("hide_sim_id", "L3", 20))

    @Test
    fun `only install level 3 without an active plug-in needs LSPosed`() {
        assertThat(needsLsposed(InstallLevel.L3, null)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.ABSENT)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.LOADING)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.DEGRADED)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.ACTIVE)).isFalse()
        assertThat(needsLsposed(InstallLevel.L1, null)).isFalse()
    }

    @Test
    fun `Protect marks the plug-in shield and updates when the plug-in becomes active`() = runTest {
        val hook = MutableStateFlow<HookState?>(HookState.ABSENT)
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(
                ProtectionState(
                    policies = listOf(PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = 1)),
                    shields = listOf(
                        ShieldState("block_2g", enabled = true, available = true),
                        ShieldState("hide_sim_id", enabled = true, available = true),
                    ),
                    updatedMs = 1,
                ),
            )
        }
        val source = object : FeatureDescriptorSource {
            override suspend fun descriptors(): List<FeatureDescriptor> = descriptors
        }
        val vm = ProtectViewModel(reader, source, Clock.systemUTC(), hook)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        val marked = vm.uiState.first { s -> s.shields.any { it.availability == ShieldAvailability.NEEDS_LSPOSED } }
        val hidden = marked.shields.single { it.featureId == "hide_sim_id" }
        assertThat(hidden.on).isFalse()
        assertThat(marked.shields.single { it.featureId == "block_2g" }.availability)
            .isEqualTo(ShieldAvailability.AVAILABLE)
        hook.value = HookState.ACTIVE
        val active = vm.uiState.first { s -> s.shields.none { it.availability == ShieldAvailability.NEEDS_LSPOSED } }
        assertThat(active.shields.single { it.featureId == "hide_sim_id" }.on).isTrue()
    }

    @Test
    fun `hook reader without a channel is not known`() = runTest {
        assertThat(HookStatusReader(null as dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel?).state.first())
            .isNull()
    }
}
