package dev.nightjar.mast.dal.registry.resolve

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.dal.registry.capability.InstallState
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.CIPHER_REQUIRE
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.DISABLE_2G
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FAKE_BS_EVENT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.FULL_INSTALL
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.ROOT
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.SERVING
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.VENDOR_ONLY
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.avail
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.backend
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.inputs
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.oem
import dev.nightjar.mast.dal.registry.capability.MergeFixtures.profile
import dev.nightjar.mast.dal.registry.capability.MergeInputs
import dev.nightjar.mast.dal.registry.capability.MergeReasons
import dev.nightjar.mast.dal.registry.capability.ProbeOutcome
import dev.nightjar.mast.dal.registry.capability.RuntimeProbe
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures.feature
import dev.nightjar.mast.dal.registry.resolve.ResolveFixtures.merged
import org.junit.Test

class FeatureResolverTest {

    private val bothAvailable = merged(
        inputs(
            backend(
                "bridge",
                SERVING to avail(AvailabilityStatus.AVAILABLE),
                ROOT to avail(AvailabilityStatus.AVAILABLE),
                CIPHER_REQUIRE to avail(AvailabilityStatus.AVAILABLE),
            ),
        ),
    )

    @Test
    fun everyRequiredCapabilityAvailableAndTheLevelMetGivesAvailable() {
        val result = FeatureResolver.resolve(feature(all = linkedSetOf(SERVING, ROOT)), bothAvailable, InstallLevel.L1)

        assertThat(result).isEqualTo(Resolution.Available(emptyList()))
    }

    @Test
    fun aDegradedCapabilityStillResolvesAvailableAndIsListed() {
        val map = merged(
            inputs(
                backend(
                    "bridge",
                    SERVING to avail(AvailabilityStatus.DEGRADED),
                    ROOT to avail(AvailabilityStatus.AVAILABLE),
                ),
            ),
        )

        val result = FeatureResolver.resolve(feature(all = linkedSetOf(ROOT, SERVING)), map, InstallLevel.L3)

        assertThat(result).isEqualTo(Resolution.Available(listOf(SERVING)))
    }

    @Test
    fun anEmptyRequirementWithTheLevelMetGivesAvailable() {
        assertThat(FeatureResolver.resolve(feature(), emptyMap(), InstallLevel.L1))
            .isEqualTo(Resolution.Available(emptyList()))
    }

    @Test
    fun anUnverifiedCapabilityBlocksTheFeature() {
        val map = merged(inputs(oem("oplus", provides = setOf(FAKE_BS_EVENT))))

        val result = FeatureResolver.resolve(feature(all = setOf(FAKE_BS_EVENT)), map, InstallLevel.L3)

        assertThat(result).isEqualTo(
            Resolution.Blocked(FAKE_BS_EVENT, AvailabilityStatus.UNVERIFIED, CapabilityReasons.UNVERIFIED, null),
        )
    }

    @Test
    fun theFirstBlockingCapabilityInDescriptorOrderIsReturned() {
        val map = merged(inputs())

        val first = FeatureResolver.resolve(feature(all = linkedSetOf(ROOT, SERVING)), map, InstallLevel.L1)
        val swapped = FeatureResolver.resolve(feature(all = linkedSetOf(SERVING, ROOT)), map, InstallLevel.L1)

        assertThat((first as Resolution.Blocked).capability).isEqualTo(ROOT)
        assertThat((swapped as Resolution.Blocked).capability).isEqualTo(SERVING)
        assertThat(first.reasonKey).isEqualTo(MergeReasons.NOT_PROVIDED)
    }

    @Test
    fun anInstallLevelBelowTheFeatureMinimumBlocksBeforeAnyCapability() {
        val result = FeatureResolver.resolve(
            feature(all = setOf(SERVING), minLevel = InstallLevel.L2),
            bothAvailable,
            InstallLevel.L1,
        )

        assertThat(result).isEqualTo(
            Resolution.Blocked(
                null,
                AvailabilityStatus.NEEDS_INSTALL,
                CapabilityReasons.NEEDS_BOOT_MODULE,
                InstallLevel.L2,
            ),
        )
    }

    @Test
    fun anUnknownInstallLevelNeverResolvesAvailable() {
        val result = FeatureResolver.resolve(feature(all = setOf(SERVING)), bothAvailable, null)

        assertThat(result).isEqualTo(
            Resolution.Blocked(
                null,
                AvailabilityStatus.UNVERIFIED,
                MergeReasons.INSTALL_LEVEL_UNKNOWN,
                InstallLevel.L1,
            ),
        )
    }

    @Test
    fun anyRequirementNeedsOneUsableCapability() {
        val oneUsableFeature = feature(any = linkedSetOf(DISABLE_2G, SERVING))
        val noneUsableFeature = feature(any = linkedSetOf(DISABLE_2G, FAKE_BS_EVENT))

        val oneUsable = FeatureResolver.resolve(oneUsableFeature, bothAvailable, InstallLevel.L1)
        val noneUsable = FeatureResolver.resolve(noneUsableFeature, bothAvailable, InstallLevel.L1)

        assertThat(oneUsable).isEqualTo(Resolution.Available(emptyList()))
        assertThat(noneUsable).isEqualTo(
            Resolution.Blocked(DISABLE_2G, AvailabilityStatus.UNAVAILABLE, MergeReasons.NOT_PROVIDED, null),
        )
    }

    @Test
    fun allAndAnyMustBothHold() {
        val result = FeatureResolver.resolve(
            feature(all = setOf(SERVING), any = linkedSetOf(DISABLE_2G)),
            bothAvailable,
            InstallLevel.L1,
        )

        assertThat((result as Resolution.Blocked).capability).isEqualTo(DISABLE_2G)
    }

    @Test
    fun aCapabilityMissingFromTheMapCountsAsNotProvided() {
        val result = FeatureResolver.resolve(feature(all = setOf(VENDOR_ONLY)), bothAvailable, InstallLevel.L3)

        assertThat(result).isEqualTo(
            Resolution.Blocked(VENDOR_ONLY, AvailabilityStatus.UNAVAILABLE, MergeReasons.NOT_PROVIDED, null),
        )
    }

    @Test
    fun aReasonKeyWithoutAStringIsReplacedByTheDefaultOfItsStatus() {
        val map = merged(
            inputs(
                backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)),
                runtime = mapOf(SERVING to RuntimeProbe("iradio_api", ProbeOutcome.Failed("cap_reason_iradio_threw"))),
            ),
        )

        val result = FeatureResolver.resolve(feature(all = setOf(SERVING)), map, InstallLevel.L1)

        assertThat(result).isEqualTo(
            Resolution.Blocked(SERVING, AvailabilityStatus.UNAVAILABLE, MergeReasons.UNAVAILABLE, null),
        )
    }

    @Test
    fun aPhoneMakerCapabilityWithoutTheHookBlocksWithTheLevelItNeeds() {
        val map = merged(
            inputs(
                oem("oplus", FAKE_BS_EVENT to avail(AvailabilityStatus.AVAILABLE)),
                install = InstallState(InstallLevel.L3, hookLoaded = false),
            ),
        )

        val result = FeatureResolver.resolve(feature(all = setOf(FAKE_BS_EVENT)), map, InstallLevel.L3)

        assertThat(result).isEqualTo(
            Resolution.Blocked(
                FAKE_BS_EVENT,
                AvailabilityStatus.NEEDS_INSTALL,
                CapabilityReasons.NEEDS_LSPOSED,
                InstallLevel.L3,
            ),
        )
    }

    @Test
    fun anInvalidDescriptorNeverResolvesAvailable() {
        val result = FeatureResolver.resolve(feature(id = "Not-Snake-Case"), bothAvailable, InstallLevel.L3)

        assertThat(result).isEqualTo(FeatureResolver.invalidFeature())
        assertThat((result as Resolution.Blocked).reasonKey).isEqualTo(ResolveReasons.INVALID_FEATURE)
    }

    @Test
    fun everyReturnedReasonKeyHasAString() {
        val maps = listOf(
            merged(MergeInputs.EMPTY),
            bothAvailable,
            merged(
                inputs(
                    oem("oplus", FAKE_BS_EVENT to avail(AvailabilityStatus.AVAILABLE)),
                    install = InstallState(null, false),
                ),
            ),
            merged(
                inputs(
                    backend("bridge", SERVING to avail(AvailabilityStatus.DEGRADED, reason = "cap_reason_made_up")),
                    runtime = mapOf(
                        ROOT to RuntimeProbe("probe", ProbeOutcome.Inconclusive("cap_reason_also_made_up")),
                    ),
                ),
            ),
        )
        val features = listOf(
            feature(all = setOf(SERVING)),
            feature(all = setOf(ROOT)),
            feature(all = setOf(FAKE_BS_EVENT), minLevel = InstallLevel.L3),
            feature(any = linkedSetOf(CIPHER_REQUIRE, DISABLE_2G)),
            feature(id = "Bad"),
        )
        val levels = listOf(null, InstallLevel.L1, InstallLevel.L2, InstallLevel.L3)
        for (map in maps) {
            for (f in features) {
                for (level in levels) {
                    val result = FeatureResolver.resolve(f, map, level)
                    if (result is Resolution.Blocked) {
                        assertThat(result.reasonKey).isIn(ResolveReasons.all)
                        assertThat(result.status).isNotEqualTo(AvailabilityStatus.AVAILABLE)
                    }
                }
            }
        }
    }

    @Test
    fun theRegistryResolverReadsTheCurrentState() {
        val registry = CapabilityRegistry(MergeInputs(install = FULL_INSTALL))
        val resolver = RegistryFeatureResolver(registry)
        val serving = feature(all = setOf(SERVING))

        assertThat(resolver.resolve(serving)).isInstanceOf(Resolution.Blocked::class.java)

        registry.putProvider(backend("bridge", SERVING to avail(AvailabilityStatus.AVAILABLE)))
        assertThat(resolver.resolve(serving)).isEqualTo(Resolution.Available(emptyList()))

        registry.setInstallState(InstallState(level = null, hookLoaded = false))
        assertThat(resolver.resolve(serving)).isInstanceOf(Resolution.Blocked::class.java)
    }
}
