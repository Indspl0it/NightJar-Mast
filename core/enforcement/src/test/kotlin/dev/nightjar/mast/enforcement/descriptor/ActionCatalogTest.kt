package dev.nightjar.mast.enforcement.descriptor

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureStatus
import dev.nightjar.mast.core.api.feature.RevertType
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.MODEM
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.NETWORK
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.sampleDescriptor
import dev.nightjar.mast.enforcement.descriptor.DescriptorFixtures.snapshot
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertThrows
import org.junit.Test

/** The shield sheet and the per-SIM availability of the action catalog. */
class ActionCatalogTest {

    private val sim1 = SimSlot(0)
    private val sim2 = SimSlot(1)

    private val network = sampleDescriptor(NETWORK)
    private val modem = sampleDescriptor(MODEM)

    // SIM 1 has every capability. SIM 2 has none.
    private val inputs = ActionCapabilityInputs { sim ->
        if (sim == sim1) {
            snapshot(
                InstallLevel.L2,
                "ctl.net_type.disable_2g",
                "ctl.nv.write",
                "ctl.backup.partitions",
                "ctl.modem.restart",
                "oem.nv.mdt_disable",
            )
        } else {
            snapshot(InstallLevel.L2)
        }
    }

    private val backups = BackupStatusSource { actionId, sim ->
        if (actionId == MODEM && sim == sim1) BackupStatus.PRESENT else BackupStatus.MISSING
    }

    private val catalog = ActionCatalog(listOf(network, modem), inputs, backups)

    @Test
    fun theSheetCarriesEveryDescriptorFieldForALiveAction() {
        val sheet = checkNotNull(catalog.sheet(NETWORK, sim1))
        assertThat(sheet.actionId).isEqualTo(NETWORK)
        assertThat(sheet.featureId).isEqualTo(NETWORK)
        assertThat(sheet.sim).isEqualTo(sim1)
        assertThat(sheet.cost).isEqualTo(network.cost)
        assertThat(sheet.revert.type).isEqualTo(RevertType.AUTOMATIC)
        assertThat(sheet.needsModemRestart).isFalse()
        assertThat(sheet.risky).isFalse()
        assertThat(sheet.minInstallLevel).isEqualTo(InstallLevel.L1)
        assertThat(sheet.status).isEqualTo(FeatureStatus.PROVEN)
        assertThat(sheet.levels).isEqualTo(network.levels)
        assertThat(sheet.availability).isInstanceOf(ActionAvailability.Available::class.java)
        // Not a modem settings file action, so no backup line.
        assertThat(sheet.backup).isNull()
    }

    @Test
    fun aModemSettingsFileActionShowsRestartAndBackup() {
        val sheet = checkNotNull(catalog.sheet(MODEM, sim1))
        assertThat(sheet.needsModemRestart).isTrue()
        assertThat(sheet.risky).isTrue()
        assertThat(sheet.revert.type).isEqualTo(RevertType.USER_CONFIRMED)
        assertThat(sheet.backup).isEqualTo(BackupStatus.PRESENT)
        assertThat(checkNotNull(catalog.sheet(MODEM, sim2)).backup).isEqualTo(BackupStatus.MISSING)
    }

    @Test
    fun availabilityIsPerSim() {
        assertThat(catalog.availability(NETWORK, sim1)).isInstanceOf(ActionAvailability.Available::class.java)
        val other = catalog.availability(NETWORK, sim2) as ActionAvailability.Unavailable
        assertThat(other.kind).isEqualTo(UnavailableKind.CAPABILITY_MISSING)
        assertThat(checkNotNull(catalog.sheet(NETWORK, sim2)).availability).isEqualTo(other)
    }

    @Test
    fun anUnknownActionHasNoSheetAndIsUnavailable() {
        assertThat(catalog.sheet("absent_action", sim1)).isNull()
        val result = catalog.availability("absent_action", sim1) as ActionAvailability.Unavailable
        assertThat(result.kind).isEqualTo(UnavailableKind.UNKNOWN_ACTION)
        assertThat(catalog.descriptor("absent_action")).isNull()
    }

    @Test
    fun aFailingCapabilitySourceGivesUnknownNeverAvailable() {
        val failing = ActionCatalog(listOf(network), { error("registry closed") }, backups)
        val result = failing.availability(NETWORK, sim1) as ActionAvailability.Unavailable
        assertThat(result.kind).isEqualTo(UnavailableKind.STATE_UNKNOWN)
        assertThat((checkNotNull(failing.sheet(NETWORK, sim1)).availability as ActionAvailability.Unavailable).kind)
            .isEqualTo(UnavailableKind.STATE_UNKNOWN)
    }

    @Test
    fun aFailingBackupSourceGivesUnknown() {
        val failing = ActionCatalog(listOf(modem), inputs, { _, _ -> error("manifest unreadable") })
        assertThat(checkNotNull(failing.sheet(MODEM, sim1)).backup).isEqualTo(BackupStatus.UNKNOWN)
    }

    @Test
    fun cancellationIsPassedOn() {
        val cancelled = ActionCatalog(listOf(modem), { throw CancellationException("stop") }, backups)
        assertThrows(CancellationException::class.java) { cancelled.availability(MODEM, sim1) }
        val cancelledBackup = ActionCatalog(listOf(modem), inputs, { _, _ -> throw CancellationException("stop") })
        assertThrows(CancellationException::class.java) { cancelledBackup.sheet(MODEM, sim1) }
    }

    @Test
    fun actionIdsAreSortedAndARepeatedIdIsRefused() {
        assertThat(ActionCatalog(listOf(network, modem), inputs, backups).actionIds).containsExactly(MODEM, NETWORK).inOrder()
        val copy = network.copy(featureId = "other_feature")
        val error = assertThrows(IllegalArgumentException::class.java) {
            ActionCatalog(listOf(network, copy, modem), inputs, backups)
        }
        assertThat(error.message).contains(NETWORK)
    }

    @Test
    fun anEmptyCatalogHasNoActions() {
        val empty = ActionCatalog(emptyList(), inputs, backups)
        assertThat(empty.actionIds).isEmpty()
        assertThat(empty.sheet(NETWORK, sim1)).isNull()
    }
}
