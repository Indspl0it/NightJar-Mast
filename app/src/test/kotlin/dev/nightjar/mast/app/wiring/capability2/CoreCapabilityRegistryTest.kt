package dev.nightjar.mast.app.wiring.capability2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.detection.FeatureAvailability
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.DeviceProfileView
import dev.nightjar.mast.dal.registry.capability.DecisionSource
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry as MergedRegistry

@OptIn(ExperimentalCoroutinesApi::class)
class CoreCapabilityRegistryTest {

    private val merged = MergedRegistry()

    private fun TestScope.view() = CoreCapabilityRegistry(
        merged = merged,
        scope = backgroundScope + UnconfinedTestDispatcher(testScheduler),
        wallMs = { 1_000L },
        device = { DeviceProfileView(it, "maker", "model", "device", 34) },
    )

    private fun entry(status: AvailabilityStatus, reason: String = "cap_reason_not_probed") = MergedAvailability(
        availability = Availability(status, reason, requiredLevel = null, confidence = AvailabilityConfidence.PROBED),
        providedBy = null,
        fallbacks = emptyList(),
        decidedBy = DecisionSource.BACKEND,
    )

    private val a = CapabilityId("obs.a")
    private val b = CapabilityId("obs.b")
    private val c = CapabilityId("obs.c")

    @Test
    fun beforeAnyInputEveryRequirementIsUnknown() = runTest {
        val view = view()

        assertThat(view.resolve(CapabilityRequirement(all = setOf(a)))).isEqualTo(FeatureAvailability.Unknown)
        assertThat(view.installLevels.value).isEmpty()
        assertThat(view.tier.value).isNull()
        assertThat(view.profile.value).isNull()
    }

    @Test
    fun aCapabilityThatTheMapDoesNotHoldBlocks() = runTest {
        val view = view()
        merged.setInstallState(InstallState(InstallLevel.L1, hookLoaded = false))

        val result = view.resolve(CapabilityRequirement(all = setOf(CapabilityId("obs.not_in_catalog"))))

        val blocked = result as FeatureAvailability.Unavailable
        assertThat(blocked.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(blocked.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
    }

    @Test
    fun resolveFollowsTheAllAndAnyRules() {
        val map = mapOf(
            a to entry(AvailabilityStatus.AVAILABLE),
            b to entry(AvailabilityStatus.DEGRADED),
            c to entry(AvailabilityStatus.UNVERIFIED),
        )

        val ok = CoreCapabilityRegistry.resolve(CapabilityRequirement(all = setOf(a, b)), map, nothingKnown = false)
        assertThat(ok).isEqualTo(FeatureAvailability.Available(setOf(b)))

        // An unverified capability never counts as available.
        val all = CoreCapabilityRegistry.resolve(CapabilityRequirement(all = setOf(a, c)), map, nothingKnown = false)
        assertThat((all as FeatureAvailability.Unavailable).blockedBy).isEqualTo(c)

        val anyOk = CoreCapabilityRegistry.resolve(CapabilityRequirement(any = setOf(c, a)), map, nothingKnown = false)
        assertThat(anyOk).isInstanceOf(FeatureAvailability.Available::class.java)

        val anyBlocked = CoreCapabilityRegistry.resolve(
            CapabilityRequirement(any = setOf(c, CapabilityId("obs.d"))),
            map,
            nothingKnown = false,
        )
        assertThat((anyBlocked as FeatureAvailability.Unavailable).blockedBy).isEqualTo(c)
    }

    @Test
    fun theViewMirrorsTheMergedMapAndNeverChangesIt() = runTest {
        val view = view()
        merged.setInstallState(InstallState(InstallLevel.L2, hookLoaded = false))
        val inputs = merged.inputs

        assertThat(view.availability.value).isEqualTo(CoreCapabilityRegistry.plain(merged.availability.value))
        val first = merged.availability.value.keys.first()
        assertThat(view.availabilityOf(first)).isEqualTo(merged[first]?.availability)
        view.resolve(CapabilityRequirement(all = setOf(first)))

        assertThat(merged.inputs).isEqualTo(inputs)
    }

    @Test
    fun installLevelsFollowTheInstallState() = runTest {
        val view = view()

        merged.setInstallState(InstallState(InstallLevel.L2, hookLoaded = false))
        assertThat(view.installLevels.value).containsExactly(InstallLevel.L1, InstallLevel.L2)

        merged.setInstallState(InstallState(level = null, hookLoaded = false))
        assertThat(view.installLevels.value).isEmpty()
    }

    @Test
    fun aMatchedProfileGivesTheDeviceFacts() = runTest {
        val view = view()

        // The view refreshes on a change of the merged map or report; this profile changes both.
        val first = merged.availability.value.keys.first()
        val declared = Availability(
            AvailabilityStatus.UNVERIFIED,
            "cap_reason_unverified",
            requiredLevel = null,
            confidence = AvailabilityConfidence.DECLARED,
        )
        merged.setProfile(ProfileInput("synthetic_profile", declared = mapOf(first to declared)))

        assertThat(view.profile.value?.profileId).isEqualTo("synthetic_profile")
        assertThat(view.refusedPlugins.value).isEmpty()
    }
}
