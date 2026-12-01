package dev.nightjar.mast.dal.registry.fallback

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.profile.BackendIds
import dev.nightjar.mast.dal.api.profile.ProfileIds
import dev.nightjar.mast.dal.registry.chipset.ChipsetCatalog
import dev.nightjar.mast.dal.registry.chipset.ChipsetTestData
import dev.nightjar.mast.dal.registry.probe.checks.ProbeFacts
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.LoadedProfile
import dev.nightjar.mast.dal.registry.profile.ProfileFixtures
import dev.nightjar.mast.dal.registry.profile.ProfileParseResult
import dev.nightjar.mast.dal.registry.profile.ProfileSelection
import org.junit.Test
import java.io.File

/** The generic profiles and the fallback choice. Synthetic profiles, plus the two bundled generic files. */
class GenericFallbackTest {

    private val genericQualcomm = bundled(ProfileIds.GENERIC_QUALCOMM)
    private val genericAosp = bundled(ProfileIds.GENERIC_AOSP)
    private val genericMediatek = bundled("generic-mediatek")
    private val genericShannon = bundled("generic-shannon")
    private val chipsets = ChipsetTestData.bundled()
    private val classifier = ChipsetClassifier(chipsets)
    private val qualcommFamily = ChipsetFamily("qualcomm")
    private val diagService: Long = checkNotNull(chipsets.get("qualcomm")?.diagQrtrService)
    private val device = parse(
        "devices/test-phone.json",
        ProfileFixtures.profileJson(id = "test-phone").toByteArray(),
    )
    private val accepted = listOf(device, genericAosp, genericQualcomm, genericMediatek, genericShannon)

    private val noMatch =
        ProfileSelection(null, ProfileSelection.Origin.NO_MATCH, overrideSaved = false, problems = emptyList())
    private val qualcommSoc = ChipsetFacts(socManufacturer = "QTI")
    private val otherSoc = ChipsetFacts(socManufacturer = "Acme Silicon", qrtrMissing = listOf(diagService))
    private val mediatekSoc = ChipsetFacts(socManufacturer = "Mediatek")
    private val exynosSoc = ChipsetFacts(socManufacturer = "Samsung")

    private val nvWrite = CapabilityId("ctl.nv.write")
    private val f3Map = CapabilityId("data.f3_map")

    // The bundled files

    @Test
    fun `generic qualcomm file has no hints, no NV paths and no OEM extension`() {
        val p = genericQualcomm.profile
        assertThat(p.backend).isEqualTo(BackendIds.QUALCOMM)
        assertThat(p.chipset).isEqualTo("qualcomm")
        assertThat(p.qrtrServices).isEmpty()
        assertThat(p.transports.diagCmd).isNull()
        assertThat(p.transports.dci).isNull()
        assertThat(p.nvAllowList).isEmpty()
        // The generic file lists the standard Qualcomm modem partitions, so a backup works on any Qualcomm phone.
        assertThat(p.backupPartitions).containsExactly(
            "modemst1", "modemst2", "fsg", "fsc", "persist", "devinfo", "modem_a", "modem_b",
        ).inOrder()
        assertThat(p.oemExtension).isNull()
        assertThat(p.tierHint).isNull()
    }

    @Test
    fun `generic aosp file uses the aosp backend and allows no NV paths`() {
        val p = genericAosp.profile
        assertThat(p.backend).isEqualTo(BackendIds.AOSP)
        assertThat(p.nvAllowList).isEmpty()
        assertThat(p.oemExtension).isNull()
        assertThat(GenericFallback.backendsFor(p)).containsExactly(BackendIds.AOSP, BackendIds.IRADIO3).inOrder()
    }

    // Chipset family

    @Test
    fun `soc manufacturer QTI or Qualcomm in any case is Qualcomm`() {
        for (name in listOf("QTI", "qti", "Qualcomm", " QUALCOMM ")) {
            assertThat(classifier.classify(ChipsetFacts(name))).isEqualTo(qualcommFamily)
        }
    }

    @Test
    fun `the DIAG QRTR service makes a phone Qualcomm whatever the property says`() {
        val facts = ChipsetFacts("SomeOem", qrtrFound = listOf(3L, diagService))
        assertThat(classifier.classify(facts)).isEqualTo(qualcommFamily)
    }

    @Test
    fun `another maker without the DIAG service is other`() {
        assertThat(classifier.classify(otherSoc)).isEqualTo(ChipsetFamily.OTHER)
    }

    @Test
    fun `no facts is unknown`() {
        assertThat(classifier.classify(ChipsetFacts.UNKNOWN)).isEqualTo(ChipsetFamily.UNKNOWN)
        assertThat(classifier.classify(ChipsetFacts("  "))).isEqualTo(ChipsetFamily.UNKNOWN)
    }

    @Test
    fun `chipset facts come from the probe facts`() {
        val facts = ChipsetFacts.from(ProbeFacts(socManufacturer = "QTI", qrtrFound = listOf(4097L)))
        assertThat(facts.socManufacturer).isEqualTo("QTI")
        assertThat(facts.qrtrFound).containsExactly(4097L)
    }

    // Selection

    @Test
    fun `no match on Qualcomm uses generic qualcomm with the qualcomm backend`() {
        val decision = GenericFallback.decide(noMatch, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_QUALCOMM)
        assertThat(decision.profile).isEqualTo(genericQualcomm)
        assertThat(decision.generic).isTrue()
        assertThat(decision.family).isEqualTo(qualcommFamily)
        assertThat(decision.activeBackends).containsExactly(BackendIds.QUALCOMM)
    }

    @Test
    fun `no match on another chipset uses generic aosp with the iradio3 backend active`() {
        val decision = GenericFallback.decide(noMatch, accepted, otherSoc, chipsets, F3MapState.NOT_CHECKED)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
        assertThat(decision.activeBackends).containsExactly(BackendIds.AOSP, BackendIds.IRADIO3).inOrder()
        assertThat(decision.family).isEqualTo(ChipsetFamily.OTHER)
    }

    @Test
    fun `no match on a Mediatek phone uses generic mediatek with no modem backend of its own`() {
        val decision = GenericFallback.decide(noMatch, accepted, mediatekSoc, chipsets, F3MapState.NOT_CHECKED)

        assertThat(decision.profileId).isEqualTo("generic-mediatek")
        assertThat(decision.profile).isEqualTo(genericMediatek)
        assertThat(decision.family).isEqualTo(ChipsetFamily("mediatek"))
        assertThat(decision.activeBackends).containsExactly(BackendIds.AOSP, BackendIds.IRADIO3).inOrder()
    }

    @Test
    fun `no match on a Samsung or Tensor phone uses generic shannon`() {
        for (maker in listOf("Samsung", "exynos", "Google")) {
            val decision = GenericFallback.decide(
                noMatch, accepted, ChipsetFacts(maker), chipsets, F3MapState.NOT_CHECKED,
            )

            assertThat(decision.profileId).isEqualTo("generic-shannon")
            assertThat(decision.family).isEqualTo(ChipsetFamily("shannon"))
        }
    }

    @Test
    fun `the generic profiles of the families without a modem backend close the NV writes and keep the log capabilities`() {
        for (soc in listOf(mediatekSoc, exynosSoc)) {
            val input = GenericFallback.decide(noMatch, accepted, soc, chipsets, F3MapState.NOT_CHECKED).profileInput!!

            assertThat(input.declared.getValue(nvWrite).reasonKey).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
            // The F3 rule belongs to families that need an F3 map. These families do not.
            assertThat(input.declared).doesNotContainKey(f3Map)
        }
    }

    @Test
    fun `a family whose chipset file is missing is an unknown phone and gets generic aosp`() {
        val onlyQualcomm = ChipsetCatalog.of(listOf(ChipsetTestData.family("qualcomm")))

        val decision = GenericFallback.decide(noMatch, accepted, mediatekSoc, onlyQualcomm, F3MapState.NOT_CHECKED)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
        assertThat(decision.family).isEqualTo(ChipsetFamily.OTHER)
    }

    @Test
    fun `an empty catalog makes every phone generic aosp`() {
        val decision = GenericFallback.decide(noMatch, accepted, qualcommSoc, ChipsetCatalog.EMPTY, F3MapState.ACTIVE)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
    }

    @Test
    fun `no match with an unknown chipset uses generic aosp`() {
        val decision = GenericFallback.decide(noMatch, accepted, ChipsetFacts.UNKNOWN, chipsets, F3MapState.NOT_CHECKED)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
        assertThat(decision.family).isEqualTo(ChipsetFamily.UNKNOWN)
    }

    @Test
    fun `a device profile match is kept and the chipset decides nothing`() {
        val matched =
            ProfileSelection(device, ProfileSelection.Origin.MATCHED, overrideSaved = false, problems = emptyList())

        val decision = GenericFallback.decide(matched, accepted, otherSoc, chipsets, F3MapState.ACTIVE)

        assertThat(decision.profile).isEqualTo(device)
        assertThat(decision.generic).isFalse()
        assertThat(decision.family).isNull()
    }

    @Test
    fun `a match on a generic match block does not count as a match`() {
        val matched =
            ProfileSelection(
                genericAosp,
                ProfileSelection.Origin.MATCHED,
                overrideSaved = false,
                problems = emptyList(),
            )

        val decision = GenericFallback.decide(matched, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_QUALCOMM)
    }

    @Test
    fun `a research override to a generic profile is kept and still generic`() {
        val override =
            ProfileSelection(
                genericAosp,
                ProfileSelection.Origin.OVERRIDE_BUNDLED,
                overrideSaved = true,
                problems = emptyList(),
            )

        val decision = GenericFallback.decide(override, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE)

        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_AOSP)
        assertThat(decision.generic).isTrue()
        assertThat(
            decision.profileInput!!.declared[nvWrite]!!.reasonKey,
        ).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
    }

    @Test
    fun `a missing generic profile gives no profile and no backend`() {
        val decision = GenericFallback.decide(noMatch, listOf(device), qualcommSoc, chipsets, F3MapState.ACTIVE)

        assertThat(decision.profile).isNull()
        assertThat(decision.profileId).isEqualTo(ProfileIds.GENERIC_QUALCOMM)
        assertThat(decision.activeBackends).isEmpty()
        assertThat(decision.profileInput).isNull()
    }

    // Capability rules

    @Test
    fun `every NV write control is unavailable on a generic profile`() {
        val input = GenericFallback.decide(noMatch, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE).profileInput!!

        assertThat(GenericFallback.NV_WRITE_CAPABILITIES).contains(nvWrite)
        for (id in GenericFallback.NV_WRITE_CAPABILITIES) {
            val availability = input.declared.getValue(id)
            assertThat(availability.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(availability.reasonKey).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
        }
    }

    @Test
    fun `a device profile with a writable NV entry keeps NV writes open`() {
        val input = GenericFallback.inputFor(device.profile, chipsets, F3MapState.ACTIVE)

        assertThat(input.declared).doesNotContainKey(nvWrite)
    }

    @Test
    fun `a device profile with only read-only NV entries closes NV writes`() {
        val readOnly = ProfileFixtures.DEFAULT_NV.replace(
            "\"revert\": \"restore_prev\"",
            "\"revert\": \"restore_prev\", \"writable\": false",
        )
        val profile = parse(
            "devices/test-phone.json",
            ProfileFixtures.profileJson(id = "test-phone", nvAllowList = readOnly).toByteArray(),
        ).profile

        val input = GenericFallback.inputFor(profile, chipsets, F3MapState.ACTIVE)

        assertThat(input.declared.getValue(nvWrite).reasonKey).isEqualTo(FallbackReasons.NO_VERIFIED_NV_PATHS)
    }

    @Test
    fun `generic qualcomm without an active F3 map closes the F3 capabilities only`() {
        for (state in listOf(F3MapState.NONE, F3MapState.NOT_CHECKED)) {
            val input = GenericFallback.decide(noMatch, accepted, qualcommSoc, chipsets, state).profileInput!!

            val f3 = input.declared.getValue(f3Map)
            assertThat(f3.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(f3.reasonKey).isEqualTo(FallbackReasons.NO_F3_MAP_FOR_BUILD)
            assertThat(input.declared).doesNotContainKey(CapabilityId("obs.meta.rrc_nas"))
            assertThat(input.declared).doesNotContainKey(CapabilityId("obs.qmi.console"))
            assertThat(input.declared).doesNotContainKey(CapabilityId("obs.raw.diag"))
        }
    }

    @Test
    fun `generic qualcomm with an active F3 map keeps the F3 capabilities open`() {
        val input = GenericFallback.decide(noMatch, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE).profileInput!!

        assertThat(input.declared).doesNotContainKey(f3Map)
    }

    @Test
    fun `the generic rules keep the profile facts`() {
        val input = GenericFallback.decide(noMatch, accepted, qualcommSoc, chipsets, F3MapState.ACTIVE).profileInput!!

        assertThat(input.profileId).isEqualTo(ProfileIds.GENERIC_QUALCOMM)
        // No OEM extension: the OEM capabilities stay unavailable from the profile facts.
        assertThat(input.declared.getValue(CapabilityId("oem.fakebs.blocked_event")).reasonKey)
            .isEqualTo(CapabilityReasons.OEM_ABSENT)
    }

    @Test
    fun `reason keys are distinct`() {
        assertThat(FallbackReasons.all).containsNoDuplicates()
    }

    private companion object {
        fun parse(name: String, bytes: ByteArray): LoadedProfile =
            when (val result = DeviceProfileParser.parse(name, bytes)) {
                is ProfileParseResult.Parsed -> LoadedProfile(name, result.profile)
                is ProfileParseResult.Invalid -> error("$name does not parse: ${result.problems}")
            }

        fun bundled(id: String): LoadedProfile {
            val file = File(assetsDir(), "devices/$id.json")
            return parse("devices/$id.json", file.readBytes())
        }

        fun assetsDir(): File {
            var dir: File? = File("").absoluteFile
            while (dir != null) {
                val candidate = File(dir, "profiles/src/main/assets")
                if (candidate.isDirectory) return candidate
                dir = dir.parentFile
            }
            error("profiles/src/main/assets not found above ${File("").absolutePath}")
        }
    }
}
