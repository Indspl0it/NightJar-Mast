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
import dev.nightjar.mast.ui.protect.home.vm.ShieldItem
import dev.nightjar.mast.ui.protect.home.vm.ShieldValue
import dev.nightjar.mast.ui.protect.home.vm.withValues
import dev.nightjar.mast.ui.protect.shield.ShieldSheetUiState
import dev.nightjar.mast.ui.protect.shield.shieldSheetState
import dev.nightjar.mast.ui.protect.shield.takesChange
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
    fun `only install level 3 with an absent or unknown plug-in needs LSPosed`() {
        assertThat(needsLsposed(InstallLevel.L3, null)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.ABSENT)).isTrue()
        assertThat(needsLsposed(InstallLevel.L3, HookState.LOADING)).isFalse()
        assertThat(needsLsposed(InstallLevel.L3, HookState.DEGRADED)).isFalse()
        assertThat(needsLsposed(InstallLevel.L3, HookState.ACTIVE)).isFalse()
        assertThat(needsLsposed(InstallLevel.L1, null)).isFalse()
    }

    @Test
    fun `an absent plug-in gives Needs LSPosed, also over absent on this phone`() {
        assertThat(lsposedAvailability(InstallLevel.L3, HookState.ABSENT, ShieldAvailability.AVAILABLE))
            .isEqualTo(ShieldAvailability.NEEDS_LSPOSED)
        assertThat(lsposedAvailability(InstallLevel.L3, HookState.ABSENT, ShieldAvailability.NOT_ON_THIS_PHONE))
            .isEqualTo(ShieldAvailability.NEEDS_LSPOSED)
        assertThat(lsposedAvailability(InstallLevel.L3, null, ShieldAvailability.AVAILABLE))
            .isEqualTo(ShieldAvailability.NEEDS_LSPOSED)
    }

    @Test
    fun `a plug-in whose hooks have not linked gives Hook not linked, distinct from no reported state`() {
        for (reported in ShieldAvailability.entries) {
            assertThat(lsposedAvailability(InstallLevel.L3, HookState.LOADING, reported))
                .isEqualTo(ShieldAvailability.HOOK_NOT_LINKED)
        }
        assertThat(ShieldAvailability.HOOK_NOT_LINKED).isNotEqualTo(ShieldAvailability.NOT_AVAILABLE_YET)
    }

    @Test
    fun `the Protect row of a shield whose hooks have not linked reads Hook not linked`() {
        val item = ShieldItem(
            featureId = "hide_sim_id",
            key = null,
            title = null,
            summary = null,
            icon = "shield",
            on = true,
            availability = ShieldAvailability.AVAILABLE,
            blockedThisWeek = 0,
        )
        val row = applyLsposed(listOf(item), descriptors, HookState.LOADING).single()
        assertThat(row.availability).isEqualTo(ShieldAvailability.HOOK_NOT_LINKED)
        assertThat(row.on).isFalse()
        assertThat(withValues(listOf(row), mapOf("hide_sim_id" to "on")).single().value)
            .isEqualTo(ShieldValue.HOOK_NOT_LINKED)
    }

    @Test
    fun `an active or degraded plug-in keeps the reported availability`() {
        for (hook in listOf(HookState.ACTIVE, HookState.DEGRADED)) {
            for (reported in ShieldAvailability.entries) {
                assertThat(lsposedAvailability(InstallLevel.L3, hook, reported)).isEqualTo(reported)
            }
        }
    }

    @Test
    fun `the shield sheet takes no change while the plug-in is absent or loads`() {
        val state = ProtectionState(
            policies = emptyList(),
            shields = listOf(ShieldState("hide_sim_id", enabled = true, available = true)),
            updatedMs = 1L,
        )
        fun sheet(hook: HookState?) = shieldSheetState("hide_sim_id", descriptors, state, null, hook) as ShieldSheetUiState.Ready
        assertThat(sheet(HookState.ABSENT).availability).isEqualTo(ShieldAvailability.NEEDS_LSPOSED)
        assertThat(sheet(HookState.ABSENT).on).isFalse()
        assertThat(sheet(HookState.ABSENT).takesChange()).isFalse()
        assertThat(sheet(HookState.LOADING).availability).isEqualTo(ShieldAvailability.HOOK_NOT_LINKED)
        assertThat(sheet(HookState.LOADING).on).isFalse()
        assertThat(sheet(HookState.LOADING).takesChange()).isFalse()
        assertThat(sheet(HookState.ACTIVE).availability).isEqualTo(ShieldAvailability.AVAILABLE)
        assertThat(sheet(HookState.ACTIVE).takesChange()).isTrue()
        // A shield with no reported state yet still takes a change: the policy engine stores it.
        val unreported = shieldSheetState("hide_sim_id", descriptors, null, null, HookState.ACTIVE) as ShieldSheetUiState.Ready
        assertThat(unreported.availability).isEqualTo(ShieldAvailability.NOT_AVAILABLE_YET)
        assertThat(unreported.takesChange()).isTrue()
    }

    @Test
    fun `a feature below install level 3 is unchanged`() {
        for (hook in listOf(null, HookState.ABSENT, HookState.LOADING, HookState.DEGRADED, HookState.ACTIVE)) {
            assertThat(lsposedAvailability(InstallLevel.L1, hook, ShieldAvailability.AVAILABLE))
                .isEqualTo(ShieldAvailability.AVAILABLE)
        }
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
