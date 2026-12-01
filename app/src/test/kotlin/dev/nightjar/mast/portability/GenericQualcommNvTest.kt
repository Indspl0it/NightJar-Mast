package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProfileInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.fallback.ChipsetFacts
import dev.nightjar.mast.dal.registry.fallback.ChipsetFamily
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.fallback.FallbackDecision
import dev.nightjar.mast.dal.registry.fallback.FallbackReasons
import dev.nightjar.mast.dal.registry.fallback.GenericFallback
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import dev.nightjar.mast.enforcement.descriptor.ActionAvailability
import dev.nightjar.mast.enforcement.descriptor.ActionAvailabilityResolver
import org.junit.Test

/**
 * An unknown Qualcomm phone gets the generic Qualcomm profile, and on it no modem setting can be
 * written: every `ctl.nv.` capability is unavailable, even when a backend claims it. The profile
 * files are the bundled ones, read with the production parser.
 */
class GenericQualcommNvTest {

    private val genericAosp = Profiles.bundled(ProfileIds.GENERIC_AOSP)
    private val genericQualcomm = Profiles.bundled(ProfileIds.GENERIC_QUALCOMM)
    private val noMatch = ProfileSelection(null, ProfileSelection.Origin.NO_MATCH, overrideSaved = false, problems = emptyList())

    /** Every modem setting control of the catalog, by its ID prefix. */
    private val nvControls: List<CapabilityId> =
        CapabilityCatalog.entries.map { it.id }.filter { it.value.startsWith(GenericFallback.NV_WRITE_PREFIX) }

    private val chipsets = Profiles.chipsets()
    private val qualcommFamily = ChipsetFamily("qualcomm")
    private val diagService: Long = checkNotNull(chipsets.get(qualcommFamily.id)?.diagQrtrService)

    /** Ways in which a phone shows that it has a Qualcomm chipset, with no device profile for it. */
    private val unknownQualcommPhones: List<ChipsetFacts> = listOf(
        ChipsetFacts(socManufacturer = "qti"),
        ChipsetFacts(socManufacturer = "QUALCOMM"),
        ChipsetFacts(socManufacturer = null, qrtrFound = listOf(diagService)),
        ChipsetFacts(socManufacturer = "someoem", qrtrFound = listOf(diagService)),
    )

    private fun decide(chipset: ChipsetFacts, f3Map: F3MapState): FallbackDecision =
        GenericFallback.decide(noMatch, listOf(genericAosp, genericQualcomm), chipset, chipsets, f3Map)

    /** A merge where the chipset backend claims every modem setting control as available. */
    private fun registry(profile: ProfileInput?, level: InstallLevel?): CapabilityRegistry = CapabilityRegistry(
        MergeInputs(
            providers = listOf(Providers.of(BackendIds.QUALCOMM, ProviderKind.BACKEND, nvControls)),
            profile = profile,
            install = InstallState(level = level, hookLoaded = level == InstallLevel.L3),
        ),
    )

    @Test
    fun `the catalog has modem setting controls and the generic rule covers each of them`() {
        assertThat(nvControls).isNotEmpty()
        assertThat(GenericFallback.NV_WRITE_CAPABILITIES).containsExactlyElementsIn(nvControls)
    }

    @Test
    fun `an unknown Qualcomm phone gets the generic Qualcomm profile`() {
        for (chipset in unknownQualcommPhones) {
            for (f3Map in F3MapState.entries) {
                val decision = decide(chipset, f3Map)
                val label = "$chipset with F3 map $f3Map"
                assertWithMessage("profile for $label").that(decision.profileId).isEqualTo(ProfileIds.GENERIC_QUALCOMM)
                assertWithMessage("generic for $label").that(decision.generic).isTrue()
                assertWithMessage("family for $label").that(decision.family).isEqualTo(qualcommFamily)
                assertWithMessage("backends for $label").that(decision.activeBackends).containsExactly(BackendIds.QUALCOMM)
                assertWithMessage("profile input for $label").that(decision.profileInput).isNotNull()
            }
        }
    }

    @Test
    fun `every modem setting control is unavailable on the generic Qualcomm profile even when a backend claims it`() {
        val levels: List<InstallLevel?> = InstallLevel.entries + listOf(null)
        for (chipset in unknownQualcommPhones) {
            for (f3Map in F3MapState.entries) {
                val decision = decide(chipset, f3Map)
                for (level in levels) {
                    val merged = registry(decision.profileInput, level).availability.value
                    for (id in nvControls) {
                        val label = "${id.value} for $chipset, F3 map $f3Map, level $level"
                        val entry = merged[id]
                        assertWithMessage("entry of $label").that(entry).isNotNull()
                        assertWithMessage("status of $label").that(entry?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
                        assertWithMessage("usable $label").that(entry?.isUsable).isFalse()
                        assertWithMessage("reason of $label")
                            .that(entry?.availability?.reasonKey).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
                    }
                }
            }
        }
    }

    @Test
    fun `the claim alone would make the controls usable, so the profile rule is what blocks them`() {
        // Control case: the same claims without a profile. Without this, the test above could
        // pass because the claims were refused.
        val merged = registry(profile = null, level = InstallLevel.L3).availability.value
        for (id in nvControls) assertWithMessage("usable ${id.value}").that(merged[id]?.isUsable).isTrue()
    }

    @Test
    fun `no action that writes modem settings resolves as available on the generic Qualcomm profile`() {
        val decision = decide(unknownQualcommPhones.first(), F3MapState.ACTIVE)
        val snapshot = registry(decision.profileInput, InstallLevel.L3).snapshot()
        val nvActions = ShippedFeatures.actions().filter { action -> action.requirement.all.any { it in nvControls } }
        for (action in nvActions) {
            assertWithMessage("result of ${action.id}")
                .that(ActionAvailabilityResolver.resolve(action, snapshot))
                .isInstanceOf(ActionAvailability.Unavailable::class.java)
        }
    }

    @Test
    fun `a phone with no chipset facts gets the generic AOSP profile and no modem setting write either`() {
        val decision = decide(ChipsetFacts.UNKNOWN, F3MapState.NOT_CHECKED)
        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
        assertThat(decision.family).isEqualTo(ChipsetFamily.UNKNOWN)
        val merged = registry(decision.profileInput, InstallLevel.L3).availability.value
        for (id in nvControls) {
            assertWithMessage("status of ${id.value}").that(merged[id]?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        }
    }
}
