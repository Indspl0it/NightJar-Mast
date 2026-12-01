package dev.nightjar.mast.app.wiring.onboarding

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.ui.onboarding.check.model.ProbeSnapshot
import dev.nightjar.mast.ui.onboarding.check.model.RootState
import org.junit.Test
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability as RegistryFeature

class AppDeviceCheckRulesTest {
    private fun inputs(
        state: BridgeAvailabilityState = BridgeAvailabilityState.UP,
        root: RootCheck? = RootCheck.GRANTED,
        tier: Tier? = Tier.T1,
        levels: Set<InstallLevel> = setOf(InstallLevel.L1),
        netType: AvailabilityStatus? = AvailabilityStatus.AVAILABLE,
        hook: HookState? = HookState.ACTIVE,
    ) = AppDeviceCheckInputs(
        bridge = BridgeAvailability(state, rootCheck = root),
        tier = tier,
        installLevels = levels,
        availability = netType?.let {
            mapOf(AppDeviceCheckRules.NET_TYPE_CONTROL to Availability(it, "test", null, AvailabilityConfidence.PROBED))
        }.orEmpty(),
        hook = hook,
    )

    private fun done(snapshot: ProbeSnapshot) = (snapshot as ProbeSnapshot.Done).result

    private val unknown: (CapabilityRequirement) -> RegistryFeature = { RegistryFeature.Unknown }

    @Test
    fun `the probe runs until the root check has a result`() {
        assertThat(AppDeviceCheckRules.snapshot(inputs(root = null), emptyList(), unknown)).isEqualTo(ProbeSnapshot.Running)
    }

    @Test
    fun `a full setup reads every check as passed`() {
        val result = done(AppDeviceCheckRules.snapshot(inputs(levels = setOf(InstallLevel.L1, InstallLevel.L2)), emptyList(), unknown))
        assertThat(result.tier).isEqualTo(Tier.T1)
        assertThat(result.root).isEqualTo(RootState.GRANTED)
        assertThat(result.modemData.available).isTrue()
        assertThat(result.radioControl.available).isTrue()
        assertThat(result.bootModuleInstalled).isTrue()
        assertThat(result.lsposedActive).isTrue()
    }

    @Test
    fun `root states map to the screen states`() {
        assertThat(AppDeviceCheckRules.rootState(RootCheck.DENIED)).isEqualTo(RootState.DENIED)
        assertThat(AppDeviceCheckRules.rootState(RootCheck.ABSENT)).isEqualTo(RootState.DENIED)
        assertThat(AppDeviceCheckRules.rootState(RootCheck.UNKNOWN)).isEqualTo(RootState.NOT_GRANTED)
    }

    @Test
    fun `unknown never reads as more than what is proven`() {
        val result = done(
            AppDeviceCheckRules.snapshot(
                inputs(state = BridgeAvailabilityState.NO_DIAG, tier = null, levels = emptySet(), netType = null, hook = HookState.LOADING),
                emptyList(),
                unknown,
            ),
        )
        assertThat(result.tier).isEqualTo(Tier.T5)
        assertThat(result.modemData.available).isFalse()
        assertThat(result.radioControl.available).isFalse()
        assertThat(result.bootModuleInstalled).isNull()
        assertThat(result.lsposedActive).isNull()
    }

    @Test
    fun `an absent hook reads as not active, a degraded one as active`() {
        assertThat(done(AppDeviceCheckRules.snapshot(inputs(hook = HookState.ABSENT), emptyList(), unknown)).lsposedActive).isFalse()
        assertThat(done(AppDeviceCheckRules.snapshot(inputs(hook = HookState.DEGRADED), emptyList(), unknown)).lsposedActive).isTrue()
    }

    @Test
    fun `a feature works without root only when every capability works at the framework tier`() {
        val framework = CapabilityCatalog.entries.first { Tier.T5 in it.typicalTiers }.id
        val bridgeOnly = CapabilityCatalog.entries.first { Tier.T5 !in it.typicalTiers }.id
        assertThat(AppDeviceCheckRules.worksWithoutRoot(CapabilityRequirement(all = setOf(framework)))).isTrue()
        assertThat(AppDeviceCheckRules.worksWithoutRoot(CapabilityRequirement(all = setOf(framework, bridgeOnly)))).isFalse()
        assertThat(AppDeviceCheckRules.worksWithoutRoot(CapabilityRequirement())).isFalse()
    }
}
