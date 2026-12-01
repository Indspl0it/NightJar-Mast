package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.enforcement.descriptor.ActionAvailability.Available
import dev.nightjar.mast.enforcement.descriptor.ActionAvailability.Unavailable
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MINIMAL
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MODEM
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.NETWORK
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.cap
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.replaceLine
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.sampleDescriptor
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.snapshot
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.state
import org.junit.Test

/** Availability: capabilities, install level and status. */
class ActionAvailabilityResolverTest {

    private val network = sampleDescriptor(NETWORK)
    private val modem = sampleDescriptor(MODEM)

    private val modemCaps = arrayOf("ctl.nv.write", "ctl.backup.partitions", "ctl.modem.restart", "oem.nv.mdt_disable")

    private fun resolve(descriptor: ActionDescriptor, snapshot: CapabilitySnapshot) =
        ActionAvailabilityResolver.resolve(descriptor, snapshot)

    private fun unavailable(result: ActionAvailability): Unavailable {
        assertThat(result).isInstanceOf(Unavailable::class.java)
        return result as Unavailable
    }

    @Test
    fun everyCheckPassedGivesAvailable() {
        assertThat(resolve(network, snapshot(InstallLevel.L1, "ctl.net_type.disable_2g"))).isEqualTo(Available(emptyList()))
        assertThat(resolve(modem, snapshot(InstallLevel.L2, *modemCaps))).isEqualTo(Available(emptyList()))
    }

    @Test
    fun aHigherInstallLevelIsEnough() {
        assertThat(resolve(network, snapshot(InstallLevel.L3, "ctl.net_type.disable_2g"))).isInstanceOf(Available::class.java)
    }

    @Test
    fun anUnknownInstallLevelIsUnavailable() {
        val result = unavailable(resolve(network, snapshot(null, "ctl.net_type.disable_2g")))
        assertThat(result.kind).isEqualTo(UnavailableKind.INSTALL_LEVEL_UNKNOWN)
        assertThat(result.reasonKey).isEqualTo(ActionAvailabilityResolver.REASON_INSTALL_LEVEL_UNKNOWN)
        assertThat(result.requiredLevel).isEqualTo(InstallLevel.L1)
    }

    @Test
    fun aLowerInstallLevelNamesTheLevelThatHelps() {
        val result = unavailable(resolve(modem, snapshot(InstallLevel.L1, *modemCaps)))
        assertThat(result.kind).isEqualTo(UnavailableKind.INSTALL_LEVEL_TOO_LOW)
        assertThat(result.requiredLevel).isEqualTo(InstallLevel.L2)
        assertThat(result.reasonKey).isEqualTo(CapabilityReasons.forMissingLevel(InstallLevel.L2))
    }

    @Test
    fun aMissingCapabilityIsNotProvided() {
        val result = unavailable(resolve(network, snapshot(InstallLevel.L1)))
        assertThat(result.kind).isEqualTo(UnavailableKind.CAPABILITY_MISSING)
        assertThat(result.capability).isEqualTo(cap("ctl.net_type.disable_2g"))
        assertThat(result.reasonKey).isEqualTo(ActionAvailabilityResolver.REASON_NOT_PROVIDED)
    }

    @Test
    fun onlyAvailableAndDegradedCountAsUsable() {
        val notUsable = listOf(
            AvailabilityStatus.UNAVAILABLE,
            AvailabilityStatus.NEEDS_INSTALL,
            AvailabilityStatus.NEEDS_PERMISSION,
            AvailabilityStatus.UNVERIFIED,
        )
        for (status in notUsable) {
            val snap = CapabilitySnapshot(mapOf(cap("ctl.net_type.disable_2g") to state(status, "cap_reason_hard_ban")), InstallLevel.L1)
            val result = unavailable(resolve(network, snap))
            assertThat(result.kind).isEqualTo(UnavailableKind.CAPABILITY_MISSING)
            // The registry's reason key is passed on.
            assertThat(result.reasonKey).isEqualTo("cap_reason_hard_ban")
        }
        val degraded = CapabilitySnapshot(mapOf(cap("ctl.net_type.disable_2g") to state(AvailabilityStatus.DEGRADED)), InstallLevel.L1)
        assertThat(resolve(network, degraded)).isEqualTo(Available(listOf(cap("ctl.net_type.disable_2g"))))
    }

    @Test
    fun aBlankReasonGetsTheDefaultKeyOfItsStatus() {
        fun keyFor(status: AvailabilityStatus, level: InstallLevel? = null): String {
            val snap = CapabilitySnapshot(mapOf(cap("ctl.net_type.disable_2g") to state(status, "", level)), InstallLevel.L1)
            return unavailable(resolve(network, snap)).reasonKey
        }
        assertThat(keyFor(AvailabilityStatus.UNVERIFIED)).isEqualTo(CapabilityReasons.UNVERIFIED)
        assertThat(keyFor(AvailabilityStatus.NEEDS_PERMISSION)).isEqualTo(ActionAvailabilityResolver.REASON_NEEDS_PERMISSION)
        assertThat(keyFor(AvailabilityStatus.NEEDS_INSTALL, InstallLevel.L3)).isEqualTo(CapabilityReasons.forMissingLevel(InstallLevel.L3))
        assertThat(keyFor(AvailabilityStatus.NEEDS_INSTALL)).isEqualTo(ActionAvailabilityResolver.REASON_UNAVAILABLE)
        assertThat(keyFor(AvailabilityStatus.UNAVAILABLE)).isEqualTo(ActionAvailabilityResolver.REASON_UNAVAILABLE)
    }

    @Test
    fun theFirstMissingCapabilityInDescriptorOrderBlocks() {
        val result = unavailable(resolve(modem, snapshot(InstallLevel.L2, "ctl.modem.restart", "oem.nv.mdt_disable")))
        assertThat(result.capability).isEqualTo(cap("ctl.nv.write"))
        val second = unavailable(resolve(modem, snapshot(InstallLevel.L2, "ctl.nv.write", "ctl.modem.restart", "oem.nv.mdt_disable")))
        assertThat(second.capability).isEqualTo(cap("ctl.backup.partitions"))
    }

    @Test
    fun oneUsableAnyCapabilityIsEnoughAndNoneBlocksWithTheFirst() {
        val viaSecond = snapshot(InstallLevel.L2, "ctl.nv.write", "ctl.backup.partitions", "ctl.nv.write_live", "oem.nv.mdt_disable")
        assertThat(resolve(modem, viaSecond)).isInstanceOf(Available::class.java)
        val none = unavailable(resolve(modem, snapshot(InstallLevel.L2, "ctl.nv.write", "ctl.backup.partitions", "oem.nv.mdt_disable")))
        assertThat(none.capability).isEqualTo(cap("ctl.modem.restart"))
    }

    @Test
    fun anInvestigateActionIsUnavailableUntilItsProofIsAvailable() {
        val noProof = unavailable(resolve(modem, snapshot(InstallLevel.L2, "ctl.nv.write", "ctl.backup.partitions", "ctl.modem.restart")))
        assertThat(noProof.kind).isEqualTo(UnavailableKind.NOT_PROVEN)
        assertThat(noProof.capability).isEqualTo(cap("oem.nv.mdt_disable"))
        assertThat(noProof.reasonKey).isEqualTo(CapabilityReasons.NOT_PROBED)
        // A degraded or unverified proof is not a proof.
        for (status in listOf(AvailabilityStatus.DEGRADED, AvailabilityStatus.UNVERIFIED)) {
            val base = snapshot(InstallLevel.L2, "ctl.nv.write", "ctl.backup.partitions", "ctl.modem.restart")
            val snap = base.copy(availability = base.availability + (cap("oem.nv.mdt_disable") to state(status)))
            assertThat(unavailable(resolve(modem, snap)).kind).isEqualTo(UnavailableKind.NOT_PROVEN)
        }
    }

    @Test
    fun aDesignActionIsNeverAvailable() {
        val design = replaceLine(MINIMAL, "status:", "status: design")
        val result = unavailable(resolve(ActionDescriptorYaml.decode(design), snapshot(InstallLevel.L3, "ctl.net_type.disable_2g")))
        assertThat(result.kind).isEqualTo(UnavailableKind.DESIGN_ONLY)
    }

    @Test
    fun feasibleAndT2OnlyActionsFollowTheirCapabilities() {
        for (status in listOf("feasible", "t2_only")) {
            val d = ActionDescriptorYaml.decode(replaceLine(MINIMAL, "status:", "status: $status"))
            assertThat(resolve(d, snapshot(InstallLevel.L1, "ctl.net_type.disable_2g"))).isInstanceOf(Available::class.java)
            assertThat(resolve(d, snapshot(InstallLevel.L1))).isInstanceOf(Unavailable::class.java)
        }
    }

    @Test
    fun aDescriptorWithProblemsIsNeverAvailable() {
        // A descriptor built in code, not decoded, can break the rules. It never resolves to available.
        val broken = network.copy(requires = ActionRequires(all = listOf("ctl.not_in_catalog")))
        val result = unavailable(resolve(broken, snapshot(InstallLevel.L3, "ctl.net_type.disable_2g")))
        assertThat(result.kind).isEqualTo(UnavailableKind.UNKNOWN_ACTION)
        assertThat(result.reasonKey).isEqualTo(ActionAvailabilityResolver.REASON_INVALID)
    }
}
