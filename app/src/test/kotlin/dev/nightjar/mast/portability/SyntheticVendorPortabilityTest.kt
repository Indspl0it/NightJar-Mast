package dev.nightjar.mast.portability

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.e2e.t5.BundledAnalyzers
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.ProviderKind
import dev.nightjar.mast.dal.registry.fallback.ChipsetFacts
import dev.nightjar.mast.dal.registry.fallback.F3MapState
import dev.nightjar.mast.dal.registry.fallback.FallbackDecision
import dev.nightjar.mast.dal.registry.fallback.FallbackReasons
import dev.nightjar.mast.dal.registry.fallback.GenericFallback
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import dev.nightjar.mast.dal.registry.resolve.FeatureMatrix
import dev.nightjar.mast.dal.registry.resolve.RegistryFeatureResolver
import dev.nightjar.mast.dal.registry.resolve.Resolution
import dev.nightjar.mast.dal.registry.resolve.ResolveReasons
import dev.nightjar.mast.enforcement.descriptor.ActionAvailability
import dev.nightjar.mast.enforcement.descriptor.ActionAvailabilityResolver
import org.junit.Test
import java.io.File

/**
 * A new phone needs only a device profile and, when it is new, a backend. This test brings up a
 * synthetic phone, "test-vendor", with its own profile, a fake backend and no OEM
 * extension. It runs the production profile parser, the profile decision, the capability merge,
 * the feature resolver and the action resolver over every shipped feature. No core, analyzer,
 * policy or UI file knows the vendor.
 */
class SyntheticVendorPortabilityTest {

    private val profile = Profiles.testVendor()

    /** What the fake backend can read on the synthetic phone: framework data only. */
    private val backendClaims: List<CapabilityId> = listOf(
        "obs.cell.serving",
        "obs.reg.state",
        "obs.net_type.current",
        "obs.sim.identity",
        "obs.esim.profiles",
    ).map(::CapabilityId)

    private fun decision(): FallbackDecision = GenericFallback.decide(
        selection = ProfileSelection(profile, ProfileSelection.Origin.MATCHED, overrideSaved = false, problems = emptyList()),
        accepted = listOf(profile, Profiles.bundled(ProfileIds.GENERIC_AOSP), Profiles.bundled(ProfileIds.GENERIC_QUALCOMM)),
        chipset = ChipsetFacts.UNKNOWN,
        chipsets = Profiles.chipsets(),
        f3Map = F3MapState.NOT_CHECKED,
    )

    private fun registry(): CapabilityRegistry {
        val decision = decision()
        val backends = decision.activeBackends.map { Providers.of(it, ProviderKind.BACKEND, backendClaims) }
        return CapabilityRegistry(
            MergeInputs(
                providers = backends,
                profile = decision.profileInput,
                install = InstallState(level = InstallLevel.L1, hookLoaded = false),
            ),
        )
    }

    @Test
    fun `the synthetic profile parses and names a new backend and no OEM extension`() {
        val parsed = profile.profile
        assertThat(parsed.profile).isEqualTo(Profiles.TEST_VENDOR_ID)
        assertThat(parsed.backend).isEqualTo(Profiles.TEST_VENDOR_BACKEND)
        assertThat(BackendIds.isKnown(parsed.backend)).isFalse()
        assertThat(ProfileIds.isGeneric(parsed.profile)).isFalse()
        assertThat(parsed.oemExtension).isNull()
        assertThat(parsed.nvAllowList).isEmpty()
    }

    @Test
    fun `the profile decision keeps the synthetic profile and runs only its fake backend`() {
        val decision = decision()
        assertThat(decision.profileId).isEqualTo(Profiles.TEST_VENDOR_ID)
        assertThat(decision.generic).isFalse()
        assertThat(decision.family).isNull()
        assertThat(decision.activeBackends).containsExactly(Profiles.TEST_VENDOR_BACKEND)
        assertThat(decision.profileInput).isNotNull()
    }

    @Test
    fun `every catalog capability gets one availability with a reason`() {
        val merged = registry().availability.value
        for (descriptor in CapabilityCatalog.entries) {
            val entry = merged[descriptor.id]
            assertWithMessage("entry for ${descriptor.id.value}").that(entry).isNotNull()
            assertWithMessage("reason of ${descriptor.id.value}").that(entry?.availability?.reasonKey).isNotEmpty()
        }
        for (id in backendClaims) {
            assertWithMessage("usable ${id.value}").that(merged[id]?.isUsable).isTrue()
            assertWithMessage("provider of ${id.value}").that(merged[id]?.providedBy).isEqualTo(Profiles.TEST_VENDOR_BACKEND)
        }
    }

    @Test
    fun `without an extension every OEM capability and every modem setting write is unavailable`() {
        val merged = registry().availability.value
        val oem = CapabilityCatalog.ofKind(CapabilityKind.OEM)
        assertThat(oem).isNotEmpty()
        for (descriptor in oem) {
            val entry = merged[descriptor.id]
            assertWithMessage("status of ${descriptor.id.value}").that(entry?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertWithMessage("reason of ${descriptor.id.value}")
                .that(entry?.availability?.reasonKey).isEqualTo(CapabilityReasons.OEM_ABSENT)
        }
        assertThat(GenericFallback.NV_WRITE_CAPABILITIES).isNotEmpty()
        for (id in GenericFallback.NV_WRITE_CAPABILITIES) {
            val entry = merged[id]
            assertWithMessage("status of ${id.value}").that(entry?.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertWithMessage("reason of ${id.value}")
                .that(entry?.availability?.reasonKey).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
        }
    }

    @Test
    fun `every analyzer feature resolves without an exception and with a displayable reason`() {
        val resolver = RegistryFeatureResolver(registry())
        val features = ShippedFeatures.analyzerFeatures()
        assertThat(features).isNotEmpty()
        for (feature in features) {
            val resolution = resolver.resolve(feature)
            if (resolution is Resolution.Blocked) {
                assertWithMessage("reason of ${feature.id}").that(ResolveReasons.all).contains(resolution.reasonKey)
            } else {
                assertWithMessage("result of ${feature.id}").that(resolution).isInstanceOf(Resolution.Available::class.java)
            }
        }
        // The matrix shows one row per feature ID. Two analyzers can serve one feature.
        val featureIds = features.map { it.id }.distinct()
        assertThat(featureIds.size).isAtMost(FeatureMatrix.MAX_FEATURES)
        val matrix = resolver.matrix(features)
        assertThat(matrix.rows.map { it.featureId }).containsExactlyElementsIn(featureIds)
        assertThat(matrix.droppedCount).isEqualTo(0)
    }

    @Test
    fun `a framework analyzer runs on the synthetic phone and a modem log analyzer is blocked`() {
        val resolver = RegistryFeatureResolver(registry())
        val framework = resolver.resolve(BundledAnalyzers.featureOf(BundledAnalyzers.byId(FRAMEWORK_ANALYZER)))
        assertThat(framework).isInstanceOf(Resolution.Available::class.java)
        val modemLog = resolver.resolve(BundledAnalyzers.featureOf(BundledAnalyzers.byId(MODEM_LOG_ANALYZER)))
        assertThat(modemLog).isInstanceOf(Resolution.Blocked::class.java)
        assertThat(ResolveReasons.all).contains((modemLog as Resolution.Blocked).reasonKey)
    }

    @Test
    fun `every enforcement action resolves without an exception and with a reason`() {
        val snapshot = registry().snapshot()
        val actions = ShippedFeatures.actions()
        assertThat(actions).isNotEmpty()
        for (action in actions) {
            when (val result = ActionAvailabilityResolver.resolve(action, snapshot)) {
                is ActionAvailability.Available -> Unit
                is ActionAvailability.Unavailable ->
                    assertWithMessage("reason of ${action.id}").that(result.reasonKey).isNotEmpty()
            }
        }
    }

    @Test
    fun `no shipped core, analyzer, policy or UI file names the synthetic vendor`() {
        val hits = ArrayList<String>()
        var scanned = 0
        for (root in SHIPPED_ROOTS) {
            val dir = RepoFiles.find(root)
            dir.walkTopDown()
                .onEnter { it.name != "build" && !it.name.startsWith(".") }
                .filter { it.isFile && it.extension in TEXT_EXTENSIONS && it.invariantSeparatorsPath.contains("/src/main/") }
                .forEach { file ->
                    scanned++
                    check(scanned <= MAX_SCANNED_FILES) { "More than $MAX_SCANNED_FILES files to scan." }
                    if (file.length() <= MAX_SCANNED_BYTES && VENDOR_TOKEN.containsMatchIn(file.readText())) {
                        hits += file.relativeTo(dir.parentFile ?: dir).invariantSeparatorsPath
                    }
                }
        }
        assertThat(scanned).isGreaterThan(0)
        assertThat(hits).isEmpty()
    }

    @Test
    fun `the synthetic profile is not bundled in the app`() {
        val bundled = RepoFiles.find(Profiles.DEVICES_DIR).listFiles()?.map { it.name }.orEmpty()
        assertThat(bundled).isNotEmpty()
        assertThat(bundled.filter { VENDOR_TOKEN.containsMatchIn(it) }).isEmpty()
        assertThat(File(RepoFiles.find(Profiles.DEVICES_DIR), "${Profiles.TEST_VENDOR_ID}.json").exists()).isFalse()
    }

    private companion object {
        const val FRAMEWORK_ANALYZER = "cloned_cell"
        const val MODEM_LOG_ANALYZER = "imsi_exposure_ratio"

        /** The shipped code that a port must not touch: the runtime and the screens. */
        val SHIPPED_ROOTS = listOf("core", "ui")
        val TEXT_EXTENSIONS = setOf("kt", "kts", "java", "xml", "yaml", "yml", "json", "properties", "txt")
        val VENDOR_TOKEN = Regex("(?i)test[-_]?vendor")
        const val MAX_SCANNED_FILES = 50_000
        const val MAX_SCANNED_BYTES = 4L * 1024L * 1024L
    }
}
