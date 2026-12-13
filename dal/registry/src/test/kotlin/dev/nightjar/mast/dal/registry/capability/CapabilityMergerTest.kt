package dev.nightjar.mast.dal.registry.capability

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityKind
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.CIPHER_REQUIRE
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.DISABLE_2G
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FAKE_BS_EVENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.ROOT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SIB_CONTENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.UNKNOWN_OBS
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.VENDOR_ONLY
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.inputs
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.meta
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.oem
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.profile
import dev.nightjar.mast.dal.registry.profile.DeviceProfile
import dev.nightjar.mast.dal.registry.profile.DeviceProfileParser
import dev.nightjar.mast.dal.registry.profile.OtaLogs
import dev.nightjar.mast.dal.registry.profile.OtaRat
import dev.nightjar.mast.dal.registry.profile.ProfileFixtures
import dev.nightjar.mast.dal.registry.profile.ProfileParseResult
import dev.nightjar.mast.dal.registry.profile.ProfileUnsupportedCapability
import dev.nightjar.mast.dal.registry.profile.UnsupportedReason
import org.junit.Test
import kotlin.random.Random

class CapabilityMergerTest {

    private val allowedStatuses = setOf(
        AvailabilityStatus.AVAILABLE,
        AvailabilityStatus.DEGRADED,
        AvailabilityStatus.NEEDS_INSTALL,
        AvailabilityStatus.UNAVAILABLE,
        AvailabilityStatus.UNVERIFIED,
    )

    /** Inputs that touch many capabilities at once, with every kind of input. */
    private fun busyInputs(): MergeInputs = inputs(
        backend(
            "bridge",
            SERVING to avail(AvailabilityStatus.AVAILABLE),
            DISABLE_2G to avail(AvailabilityStatus.AVAILABLE),
        ),
        backend("framework", SERVING to avail(AvailabilityStatus.DEGRADED, AvailabilityConfidence.DECLARED)),
        oem(
            "oplus",
            FAKE_BS_EVENT to avail(AvailabilityStatus.AVAILABLE),
            VENDOR_ONLY to avail(AvailabilityStatus.AVAILABLE),
        ),
        backend("old_backend", ROOT to avail(AvailabilityStatus.AVAILABLE), apiLevels = 2..3),
        profile = profile(SIB_CONTENT to avail(AvailabilityStatus.UNAVAILABLE)),
        runtime = mapOf(ROOT to RuntimeProbe("su_check", ProbeOutcome.Passed)),
        install = InstallState(InstallLevel.L2, hookLoaded = false),
    )

    @Test
    fun withNoInputEveryCatalogCapabilityHasExactlyOneUnavailableEntry() {
        val result = CapabilityMerger.merge(MergeInputs.EMPTY)

        assertThat(result.availability.keys.toList())
            .containsExactlyElementsIn(CapabilityCatalog.entries.map { it.id })
            .inOrder()
        result.availability.forEach { (id, merged) ->
            assertThat(merged.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            val expected = if (id.kind == CapabilityKind.FUTURE) {
                CapabilityReasons.FUTURE_STANDARD
            } else {
                MergeReasons.NOT_PROVIDED
            }
            assertThat(merged.availability.reasonKey).isEqualTo(expected)
            assertThat(merged.providedBy).isNull()
        }
    }

    @Test
    fun withMixedInputsEveryCatalogCapabilityStillHasOneEntryWithAnAllowedStatus() {
        val result = CapabilityMerger.merge(busyInputs())

        val catalogIds = CapabilityCatalog.entries.map { it.id }
        assertThat(result.availability.keys.toList()).containsExactlyElementsIn(catalogIds + VENDOR_ONLY).inOrder()
        result.availability.values.forEach { merged ->
            assertThat(merged.status).isIn(allowedStatuses)
            assertThat(MergeReasons.isValid(merged.availability.reasonKey)).isTrue()
            if (merged.status == AvailabilityStatus.NEEDS_INSTALL) {
                assertThat(merged.availability.requiredLevel).isNotNull()
            }
        }
        assertThat(result.report.decisions.keys).containsExactlyElementsIn(result.availability.keys).inOrder()
        result.report.decisions.values.forEach { steps ->
            assertThat(steps.count { it.outcome == StepOutcome.DECIDED }).isEqualTo(1)
        }
    }

    @Test
    fun theResultDoesNotDependOnTheInputOrder() {
        val base = busyInputs()
        val expected = CapabilityMerger.merge(base)
        val random = Random(seed = 7)
        repeat(10) {
            val shuffled = base.copy(providers = base.providers.shuffled(random))
            assertThat(CapabilityMerger.merge(shuffled)).isEqualTo(expected)
        }
    }

    @Test
    fun aRefusedPlugInIsReportedForHealthAndNotMerged() {
        val result = CapabilityMerger.merge(busyInputs())

        assertThat(result.report.rejectedPlugins)
            .containsExactly(PluginRejected("old_backend", 1, 2..3, CORE_API_LEVEL))
        // The root capability comes from the runtime probe, not from the refused plug-in.
        assertThat(result.availability[ROOT]?.providedBy).isEqualTo("su_check")
    }

    @Test
    fun anEmptyApiRangeIsRefused() {
        val broken = backend("broken", SERVING to avail(AvailabilityStatus.AVAILABLE), apiLevels = 3..1)
        val result = CapabilityMerger.merge(inputs(broken))

        assertThat(result.report.rejectedPlugins.map { it.id }).containsExactly("broken")
        assertThat(result.availability[SERVING]?.availability?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
    }

    @Test
    fun aPhoneMakerCapabilityOutsideTheCatalogIsAddedAndNeedsTheHook() {
        val extension = oem("oplus", VENDOR_ONLY to avail(AvailabilityStatus.AVAILABLE))

        val loaded = CapabilityMerger.merge(inputs(extension))
        assertThat(loaded.availability[VENDOR_ONLY]?.providedBy).isEqualTo("oplus")

        val hookMissing = InstallState(InstallLevel.L3, hookLoaded = false)
        val notLoaded = CapabilityMerger.merge(inputs(extension, install = hookMissing))
        val merged = checkNotNull(notLoaded.availability[VENDOR_ONLY])
        assertThat(merged.status).isEqualTo(AvailabilityStatus.NEEDS_INSTALL)
        assertThat(merged.availability.requiredLevel).isEqualTo(InstallLevel.L3)
    }

    @Test
    fun aClaimForAnUnknownCapabilityIsIgnoredAndReported() {
        val bridge = backend("bridge", UNKNOWN_OBS to avail(AvailabilityStatus.AVAILABLE))
        val result = CapabilityMerger.merge(inputs(bridge))

        assertThat(result.availability).doesNotContainKey(UNKNOWN_OBS)
        assertThat(result.report.ignoredInputs)
            .contains(IgnoredInput("bridge", UNKNOWN_OBS.value, IgnoreCause.UNKNOWN_CAPABILITY))
    }

    @Test
    fun runtimeProbesAndDeclarationsForUnknownCapabilitiesAreIgnored() {
        val result = CapabilityMerger.merge(
            inputs(
                profile = profile(UNKNOWN_OBS to avail(AvailabilityStatus.AVAILABLE)),
                runtime = mapOf(
                    UNKNOWN_OBS to RuntimeProbe("probe_a", ProbeOutcome.Passed),
                    VENDOR_ONLY to RuntimeProbe("probe_b", ProbeOutcome.Passed),
                ),
            ),
        )

        assertThat(result.availability).doesNotContainKey(UNKNOWN_OBS)
        // No accepted extension lists the vendor capability, so a probe alone cannot add it.
        assertThat(result.availability).doesNotContainKey(VENDOR_ONLY)
        assertThat(result.report.ignoredInputs.map { it.cause }.toSet()).containsExactly(IgnoreCause.UNKNOWN_CAPABILITY)
        assertThat(result.report.ignoredInputs).hasSize(3)
    }

    @Test
    fun invalidPlugInAndProbeNamesAreIgnored() {
        val result = CapabilityMerger.merge(
            inputs(
                backend(" ", SERVING to avail(AvailabilityStatus.AVAILABLE)),
                backend("bad\u0000name", SERVING to avail(AvailabilityStatus.AVAILABLE)),
                backend(
                    "x".repeat(CapabilityMerger.MAX_NAME_LENGTH + 1),
                    SERVING to avail(AvailabilityStatus.AVAILABLE),
                ),
                runtime = mapOf(ROOT to RuntimeProbe("", ProbeOutcome.Passed)),
            ),
        )

        assertThat(result.availability[SERVING]?.availability?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
        assertThat(result.availability[ROOT]?.availability?.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
        assertThat(result.report.ignoredInputs.count { it.cause == IgnoreCause.INVALID_NAME }).isEqualTo(4)
        result.report.ignoredInputs.forEach {
            assertThat(it.sourceId.length).isAtMost(CapabilityMerger.MAX_NAME_LENGTH)
        }
    }

    @Test
    fun duplicatePlugInsAreReported() {
        val result = CapabilityMerger.merge(
            inputs(
                backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE), version = 2),
                backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE), version = 1),
            ),
        )

        assertThat(result.report.ignoredInputs)
            .containsExactly(IgnoredInput("bridge", null, IgnoreCause.DUPLICATE_PLUGIN))
    }

    @Test
    fun providersAboveTheLimitAreIgnoredAndCounted() {
        val providers = (0 until CapabilityMerger.MAX_PROVIDERS + 6).map { i ->
            backend("backend_" + pad(i, 3), SERVING to avail(AvailabilityStatus.AVAILABLE))
        }
        val result = CapabilityMerger.merge(MergeInputs(providers = providers, install = MergeFixtures.FULL_INSTALL))

        val overLimit = result.report.ignoredInputs.filter { it.cause == IgnoreCause.OVER_LIMIT }
        val expectedOverLimit = (64 until 70).map { "backend_" + pad(it, 3) }
        assertThat(overLimit.map { it.sourceId }).containsExactlyElementsIn(expectedOverLimit)
        val merged = checkNotNull(result.availability[SERVING])
        assertThat(merged.providedBy).isEqualTo("backend_000")
        assertThat(merged.fallbacks).hasSize(CapabilityMerger.MAX_PROVIDERS - 1)
    }

    @Test
    fun theReportListsAtMostTheLimitAndCountsTheRest() {
        val providers = (0 until 100).map { i ->
            oem("inactive_" + pad(i, 3), FAKE_BS_EVENT to avail(AvailabilityStatus.AVAILABLE), active = false)
        }
        val result = CapabilityMerger.merge(MergeInputs(providers = providers))

        assertThat(result.report.ignoredInputs).hasSize(CapabilityMerger.MAX_RECORDED)
        assertThat(result.report.droppedCount).isEqualTo(100 - CapabilityMerger.MAX_RECORDED)
    }

    @Test
    fun phoneMakerCapabilitiesOutsideTheCatalogAreBounded() {
        val ids = (0 until CapabilityMerger.MAX_VENDOR_CAPABILITIES + 10).map {
            CapabilityId("oem.testmaker.cap_" + pad(it, 3))
        }
        val extension = ProviderInput(meta("oplus", ids.toSet()), ProviderKind.OEM_EXTENSION)

        val result = CapabilityMerger.merge(inputs(extension))

        val expectedSize = CapabilityCatalog.entries.size + CapabilityMerger.MAX_VENDOR_CAPABILITIES
        assertThat(result.availability.size).isEqualTo(expectedSize)
        assertThat(result.availability).doesNotContainKey(ids.last())
        assertThat(result.report.ignoredInputs.count { it.cause == IgnoreCause.OVER_LIMIT }).isEqualTo(10)
    }

    @Test
    fun claimsAboveTheLimitPerProviderAreIgnored() {
        val ids = (0 until CapabilityMerger.MAX_CLAIMS_PER_PROVIDER + 3).map {
            CapabilityId("oem.testmaker.c" + pad(it, 4))
        }
        val extension = ProviderInput(meta("oplus", ids.toSet()), ProviderKind.OEM_EXTENSION)

        val result = CapabilityMerger.merge(inputs(extension))

        // 515 IDs: 259 are above the vendor limit, 3 above the claim limit, and of the first 512
        // claims the 256 IDs above the vendor limit are unknown. Each one is listed or counted.
        val vendorOverflow = ids.size - CapabilityMerger.MAX_VENDOR_CAPABILITIES
        val claimOverflow = ids.size - CapabilityMerger.MAX_CLAIMS_PER_PROVIDER
        val unknownInFirstClaims = CapabilityMerger.MAX_CLAIMS_PER_PROVIDER - CapabilityMerger.MAX_VENDOR_CAPABILITIES
        val report = result.report
        assertThat(report.ignoredInputs.size + report.droppedCount)
            .isEqualTo(vendorOverflow + claimOverflow + unknownInFirstClaims)
        assertThat(report.ignoredInputs).hasSize(CapabilityMerger.MAX_RECORDED)
        val expectedSize = CapabilityCatalog.entries.size + CapabilityMerger.MAX_VENDOR_CAPABILITIES
        assertThat(result.availability.size).isEqualTo(expectedSize)
    }

    private fun pad(value: Int, width: Int): String = value.toString().padStart(width, '0')

    @Test
    fun theTraceShowsTheDecidingInputTheFallbackAndTheOverriddenInputs() {
        val result = CapabilityMerger.merge(
            inputs(
                backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)),
                backend("framework", SERVING to avail(AvailabilityStatus.AVAILABLE, AvailabilityConfidence.DECLARED)),
                backend("broken", SERVING to avail(AvailabilityStatus.UNAVAILABLE)),
            ),
        )

        val steps = checkNotNull(result.report.decisions[SERVING])
        assertThat(steps.map { it.sourceId to it.outcome }).containsExactly(
            "bridge" to StepOutcome.DECIDED,
            "framework" to StepOutcome.FALLBACK,
            "broken" to StepOutcome.OVERRIDDEN,
        ).inOrder()
    }

    @Test
    fun noRestrictionCanMakeAnUnusableCapabilityUsable() {
        // Every catalog capability without a provider stays unusable whatever the install state.
        listOf(
            InstallState(null, false),
            InstallState(InstallLevel.L1, false),
            InstallState(InstallLevel.L3, true),
        ).forEach { install ->
            val result = CapabilityMerger.merge(MergeInputs(install = install))
            assertThat(result.availability.values.none { it.isUsable }).isTrue()
        }
    }

    @Test
    fun profileFactsComeFromTheDeviceProfile() {
        val parsed = DeviceProfileParser.parse("test-phone.json", ProfileFixtures.profileBytes())
        check(parsed is ProfileParseResult.Parsed) { "fixture must parse: $parsed" }
        val encrypted = parsed.profile.copy(otaLogs = OtaLogs.ENCRYPTED)

        val facts = ProfileInput.from(encrypted)

        assertThat(facts.profileId).isEqualTo("test-phone")
        // Plain modem log capabilities are unavailable when the logs are encrypted.
        assertThat(facts.declared[SIB_CONTENT]?.reasonKey).isEqualTo(CapabilityReasons.T2_ONLY)
        // The fixture names no OEM extension.
        assertThat(facts.declared[FAKE_BS_EVENT]?.reasonKey).isEqualTo(CapabilityReasons.OEM_ABSENT)
        assertThat(facts.declared.values.map { it.status }.toSet()).containsExactly(AvailabilityStatus.UNAVAILABLE)
    }

    private fun profileWithUnsupported(): DeviceProfile {
        val text = ProfileFixtures.profileJson(
            extra = """
                "unsupported_capabilities": [
                  { "id": "ctl.cipher.require", "reason": "modem_unsupported" },
                  { "id": "ctl.transparency.enable", "reason": "oem_absent" },
                  { "id": "oem.testmaker.extra_signal", "reason": "no_diag" }
                ]
            """.trimIndent(),
        )
        val parsed = DeviceProfileParser.parse("test-phone.json", text.toByteArray(Charsets.UTF_8))
        check(parsed is ProfileParseResult.Parsed) { "fixture must parse: $parsed" }
        return parsed.profile.copy(otaLogs = OtaLogs.PLAINTEXT, oemExtension = "testmaker")
    }

    @Test
    fun unsupportedCapabilitiesOfTheProfileAreDeclaredUnavailableWithTheirReason() {
        val facts = ProfileInput.from(profileWithUnsupported())

        assertThat(facts.declared.keys).containsExactly(
            CapabilityId("ctl.cipher.require"),
            CapabilityId("ctl.transparency.enable"),
            CapabilityId("oem.testmaker.extra_signal"),
        )
        assertThat(facts.declared.getValue(CapabilityId("ctl.cipher.require")).reasonKey)
            .isEqualTo(MergeReasons.MODEM_UNSUPPORTED)
        assertThat(facts.declared.getValue(CapabilityId("ctl.transparency.enable")).reasonKey)
            .isEqualTo(CapabilityReasons.OEM_ABSENT)
        assertThat(facts.declared.getValue(CapabilityId("oem.testmaker.extra_signal")).reasonKey)
            .isEqualTo("cap_reason_no_diag")
        facts.declared.values.forEach {
            assertThat(it.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
            assertThat(it.confidence).isEqualTo(AvailabilityConfidence.DECLARED)
        }
    }

    @Test
    fun anUnsupportedCapabilityStaysUnavailableEvenWhenABackendClaimsItWorks() {
        val facts = ProfileInput.from(profileWithUnsupported())
        val result = CapabilityMerger.merge(
            inputs(
                backend("bridge", CIPHER_REQUIRE to avail(AvailabilityStatus.AVAILABLE)),
                profile = facts,
            ),
        )

        val merged = result.availability.getValue(CIPHER_REQUIRE)
        assertThat(merged.status).isEqualTo(AvailabilityStatus.UNAVAILABLE)
        assertThat(merged.availability.reasonKey).isEqualTo(MergeReasons.MODEM_UNSUPPORTED)
        assertThat(merged.isUsable).isFalse()
    }

    @Test
    fun aListedCapabilityNobodyKnowsIsIgnoredAndRecorded() {
        val unknown = CapabilityId("obs.not_in_catalog")
        val facts = ProfileInput(
            profileId = "test-phone",
            declared = mapOf(unknown to avail(AvailabilityStatus.UNAVAILABLE, AvailabilityConfidence.DECLARED)),
        )

        val result = CapabilityMerger.merge(inputs(profile = facts))

        assertThat(result.availability).doesNotContainKey(unknown)
        assertThat(result.report.ignoredInputs)
            .contains(IgnoredInput("test-phone", unknown.value, IgnoreCause.UNKNOWN_CAPABILITY))
    }

    @Test
    fun anUnsupportedListOverridesTheEncryptedLogsReasonForThatCapability() {
        val encrypted = profileWithUnsupported().copy(otaLogs = OtaLogs.ENCRYPTED)
        val withSib = encrypted.copy(
            unsupportedCapabilities = encrypted.unsupportedCapabilities +
                ProfileUnsupportedCapability(SIB_CONTENT.value, UnsupportedReason.MODEM_UNSUPPORTED),
        )

        val facts = ProfileInput.from(withSib)

        assertThat(facts.declared.getValue(SIB_CONTENT).reasonKey).isEqualTo(MergeReasons.MODEM_UNSUPPORTED)
    }

    @Test
    fun oneNetworkTypeInPlainTextKeepsThePlainLogCapabilities() {
        val parsed = DeviceProfileParser.parse("test-phone.json", ProfileFixtures.profileBytes())
        check(parsed is ProfileParseResult.Parsed) { "fixture must parse: $parsed" }
        val base = parsed.profile.copy(otaLogs = OtaLogs.ENCRYPTED, oemExtension = "testmaker")

        // Encrypted for every type: the capabilities that need plain logs are unavailable.
        assertThat(ProfileInput.from(base).declared[SIB_CONTENT]?.reasonKey).isEqualTo(CapabilityReasons.T2_ONLY)
        // The LTE and GSM logs are in plain text: nothing is declared.
        val mixed = base.copy(otaRats = mapOf(OtaRat.LTE to OtaLogs.PLAINTEXT, OtaRat.GSM to OtaLogs.PLAINTEXT))
        assertThat(ProfileInput.from(mixed).declared).isEmpty()
        // Per-type values that all say encrypted give the old result.
        val allEncrypted = base.copy(otaRats = OtaRat.entries.associateWith { OtaLogs.ENCRYPTED })
        assertThat(ProfileInput.from(allEncrypted).declared[SIB_CONTENT]?.reasonKey)
            .isEqualTo(CapabilityReasons.T2_ONLY)
        // A profile value of plain text with one encrypted type is still plain for the others.
        val plainWithOneEncrypted = base.copy(
            otaLogs = OtaLogs.PLAINTEXT,
            otaRats = mapOf(OtaRat.NR to OtaLogs.ENCRYPTED),
        )
        assertThat(ProfileInput.from(plainWithOneEncrypted).declared).isEmpty()
    }

    @Test
    fun profileWithPlainLogsAndAnExtensionDeclaresNothing() {
        val parsed = DeviceProfileParser.parse("test-phone.json", ProfileFixtures.profileBytes())
        check(parsed is ProfileParseResult.Parsed) { "fixture must parse: $parsed" }
        val plain = parsed.profile.copy(otaLogs = OtaLogs.PLAINTEXT, oemExtension = "testmaker")

        assertThat(ProfileInput.from(plain).declared).isEmpty()
    }

    @Test
    fun aProbeFailureFromOneProviderDoesNotHideAnotherProvider() {
        val failed = ProviderInput(
            meta = meta("bridge", setOf(SERVING)),
            kind = ProviderKind.BACKEND,
            claims = mapOf(SERVING to avail(AvailabilityStatus.UNAVAILABLE, reason = MergeReasons.PROBE_FAILED)),
            probeFailure = ProviderProbeFailure.ERROR,
        )
        val result = CapabilityMerger.merge(
            inputs(
                failed,
                backend("framework", SERVING to avail(AvailabilityStatus.AVAILABLE, AvailabilityConfidence.DECLARED)),
            ),
        )

        assertThat(result.availability[SERVING]?.providedBy).isEqualTo("framework")
    }
}
