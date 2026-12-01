package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergedAvailability
import dev.nightjar.mast.dal.registry.capability.ProviderInput
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.fallback.ChipsetFacts
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.fallback.GenericFallback
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import dev.nightjar.mast.dal.registry.resolve.RegistryFeatureResolver
import dev.nightjar.mast.dal.registry.resolve.Resolution
import dev.nightjar.mast.dal.registry.resolve.ResolveReasons
import dev.nightjar.mast.enforcement.descriptor.ActionAvailabilityResolver
import org.junit.Test

/**
 * The OEM extension is optional. This test starts the capability pipeline of the
 * reference phone two times: with the extension in the plug-in set, and with the extension left
 * out, as when its module is not in the dependency graph. Every feature that does not need a
 * capability that only the extension supplies keeps its availability.
 *
 * The backends are fakes that claim their capabilities. The profile, the profile decision, the
 * merge, the feature resolver and the action resolver are the production code.
 */
class OemExtensionRemovalTest {

    private val profile = Profiles.bundled(ProfileIds.ONEPLUS13_CPH2649)
    private val extensionId: String = checkNotNull(profile.profile.oemExtension) { "The reference profile names no extension." }

    /** The framework backend: what every phone gives without root. */
    private val frameworkBackend: ProviderInput = Providers.of(
        BackendIds.AOSP,
        ProviderKind.BACKEND,
        listOf(SHARED, CapabilityId("obs.cell.serving"), CapabilityId("obs.net_type.current")),
    )

    /** The chipset backend: every observation, data and context capability except the OEM kernel log. */
    private val chipsetBackend: ProviderInput = Providers.of(
        profile.profile.backend,
        ProviderKind.BACKEND,
        CapabilityCatalog.entries
            .filter { it.kind in CHIPSET_KINDS && !it.id.value.startsWith(OEM_KERNEL_LOG_PREFIX) }
            .map { it.id },
    )

    /** The extension: the OEM controls, the OEM kernel log and one capability it shares. */
    private val extension: ProviderInput = Providers.of(
        extensionId,
        ProviderKind.OEM_EXTENSION,
        CapabilityCatalog.entries
            .filter { it.kind == CapabilityKind.OEM || it.id.value.startsWith(OEM_KERNEL_LOG_PREFIX) }
            .map { it.id } + SHARED,
    )

    private fun inputs(withExtension: Boolean): MergeInputs {
        val decision = GenericFallback.decide(
            selection = ProfileSelection(profile, ProfileSelection.Origin.MATCHED, overrideSaved = false, problems = emptyList()),
            accepted = listOf(profile, Profiles.bundled(ProfileIds.GENERIC_AOSP), Profiles.bundled(ProfileIds.GENERIC_QUALCOMM)),
            chipset = ChipsetFacts.UNKNOWN,
            chipsets = Profiles.chipsets(),
            f3Map = F3MapState.NOT_CHECKED,
        )
        check(decision.profileId == ProfileIds.ONEPLUS13_CPH2649) { "The reference profile was not kept." }
        val providers = listOf(frameworkBackend, chipsetBackend) + if (withExtension) listOf(extension) else emptyList()
        return MergeInputs(
            providers = providers,
            profile = decision.profileInput,
            install = InstallState(level = InstallLevel.L3, hookLoaded = true),
        )
    }

    private val withExtension = CapabilityRegistry(inputs(withExtension = true))
    private val withoutExtension = CapabilityRegistry(inputs(withExtension = false))

    private val before: Map<CapabilityId, MergedAvailability> get() = withExtension.availability.value
    private val after: Map<CapabilityId, MergedAvailability> get() = withoutExtension.availability.value

    /** The capabilities that the extension supplied while it was in the plug-in set. */
    private val extensionOnly: Set<CapabilityId>
        get() = before.filterValues { it.providedBy == extensionId }.keys

    @Test
    fun `the extension supplies capabilities while it is in the plug-in set`() {
        assertThat(extensionOnly).isNotEmpty()
        for (id in extensionOnly) assertWithMessage("usable ${id.value}").that(before[id]?.isUsable).isTrue()
    }

    @Test
    fun `leaving the extension out changes no capability that a backend supplies`() {
        val others = before.keys - extensionOnly
        assertThat(others).isNotEmpty()
        for (id in others) {
            val old = before[id]
            val new = after[id]
            assertWithMessage("entry for ${id.value}").that(new).isNotNull()
            assertWithMessage("status of ${id.value}").that(new?.status).isEqualTo(old?.status)
            assertWithMessage("reason of ${id.value}").that(new?.availability?.reasonKey).isEqualTo(old?.availability?.reasonKey)
            assertWithMessage("provider of ${id.value}").that(new?.providedBy).isEqualTo(old?.providedBy)
        }
    }

    @Test
    fun `a capability that a backend also supplies keeps its backend`() {
        val old = before[SHARED]
        assertThat(old?.providedBy).isNotEqualTo(extensionId)
        assertThat(old?.fallbacks).contains(extensionId)
        val new = after[SHARED]
        assertThat(new?.isUsable).isTrue()
        assertThat(new?.providedBy).isEqualTo(old?.providedBy)
        assertThat(new?.fallbacks).doesNotContain(extensionId)
    }

    @Test
    fun `without the extension its capabilities are unavailable with a reason`() {
        for (id in extensionOnly) {
            val new = after[id]
            assertWithMessage("entry for ${id.value}").that(new).isNotNull()
            assertWithMessage("usable ${id.value}").that(new?.isUsable).isFalse()
            assertWithMessage("reason of ${id.value}").that(new?.availability?.reasonKey).isNotEmpty()
        }
    }

    @Test
    fun `every analyzer feature that does not need the extension keeps its availability`() {
        val features = ShippedFeatures.analyzerFeatures()
        val oldResolver = RegistryFeatureResolver(withExtension)
        val newResolver = RegistryFeatureResolver(withoutExtension)
        val independent = features.filter { feature -> feature.requires.ids.none { it in extensionOnly } }
        assertThat(independent).isNotEmpty()
        var availableBefore = 0
        for (feature in independent) {
            val old = oldResolver.resolve(feature)
            if (old is Resolution.Available) availableBefore++
            assertWithMessage("result of ${feature.id}").that(newResolver.resolve(feature)).isEqualTo(old)
        }
        // The comparison means something only when some features run.
        assertThat(availableBefore).isGreaterThan(0)
        for (feature in features - independent.toSet()) {
            val new = newResolver.resolve(feature)
            if (new is Resolution.Blocked) {
                assertWithMessage("reason of ${feature.id}").that(ResolveReasons.all).contains(new.reasonKey)
            }
        }
    }

    @Test
    fun `every enforcement action that does not need the extension keeps its availability`() {
        val actions = ShippedFeatures.actions()
        assertThat(actions).isNotEmpty()
        val oldSnapshot = withExtension.snapshot()
        val newSnapshot = withoutExtension.snapshot()
        val independent = actions.filter { action -> action.requirement.ids.none { it in extensionOnly } }
        assertThat(independent).isNotEmpty()
        for (action in independent) {
            assertWithMessage("result of ${action.id}")
                .that(ActionAvailabilityResolver.resolve(action, newSnapshot))
                .isEqualTo(ActionAvailabilityResolver.resolve(action, oldSnapshot))
        }
        // An action that needs the extension resolves too. It never throws.
        for (action in actions - independent.toSet()) ActionAvailabilityResolver.resolve(action, newSnapshot)
    }

    @Test
    fun `removing the extension at run time gives the same map as a graph without it`() {
        val registry = CapabilityRegistry(inputs(withExtension = true))
        registry.removeProvider(extensionId)
        assertThat(registry.inputs.providers.map { it.meta.id }).doesNotContain(extensionId)
        assertThat(registry.availability.value).isEqualTo(after)
    }

    private companion object {
        /** The registration state: the framework, the chipset backend and the extension all give it. */
        val SHARED = CapabilityId("obs.reg.state")

        /** The OEM kernel log capabilities. Only the extension reads that log. */
        const val OEM_KERNEL_LOG_PREFIX = "obs.okl."

        val CHIPSET_KINDS = setOf(CapabilityKind.OBS, CapabilityKind.DATA, CapabilityKind.CTX, CapabilityKind.SYS)
    }
}
