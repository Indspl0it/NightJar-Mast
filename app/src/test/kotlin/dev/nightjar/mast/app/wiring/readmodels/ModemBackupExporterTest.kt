package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackupExport
import dev.nightjar.mast.ui.protect.rules.modem.ModemExportFailure
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ModemBackupExporterTest {
    private fun failed(reason: ModemExportFailure) = ModemBackupExport.Failed(reason)

    @Test
    fun eachBridgeOutcomeGivesOneResult() {
        val path = "/storage/emulated/0/Download/NightJar/modem-backup-1700000000000"
        val cases = mapOf(
            CommandOutcome.Success(path.toByteArray()) to ModemBackupExport.Done(path),
            CommandOutcome.Success(ByteArray(0)) to failed(ModemExportFailure.COPY_FAILED),
            CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "no_backup") to failed(ModemExportFailure.NO_BACKUP),
            CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "export_busy") to failed(ModemExportFailure.COPY_FAILED),
            CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "not_connected") to failed(ModemExportFailure.BRIDGE_DOWN),
            CommandOutcome.Timeout to failed(ModemExportFailure.TIMEOUT),
            CommandOutcome.Failed("export_failed") to failed(ModemExportFailure.COPY_FAILED),
            CommandOutcome.Unsupported to failed(ModemExportFailure.COPY_FAILED),
        )
        for ((outcome, expected) in cases) {
            assertThat(BridgeModemBackupExporter.resultOf(outcome)).isEqualTo(expected)
        }
    }

    @Test
    fun aDoneCopyScansTheFolderAndItsFilesAndAFailureScansNothing() = runTest {
        val scanned = mutableListOf<List<String>>()
        val done = BridgeModemBackupExporter(
            send = { CommandOutcome.Success("/d/NightJar/modem-backup-1/".toByteArray()) },
            partitions = { listOf("modemst1", "fsg") },
            scan = { scanned += it },
        )
        assertThat(done.export()).isEqualTo(ModemBackupExport.Done("/d/NightJar/modem-backup-1/"))
        assertThat(scanned.single()).containsExactly(
            "/d/NightJar/modem-backup-1",
            "/d/NightJar/modem-backup-1/manifest.json",
            "/d/NightJar/modem-backup-1/modemst1.img",
            "/d/NightJar/modem-backup-1/fsg.img",
        ).inOrder()

        val late = BridgeModemBackupExporter(send = { CommandOutcome.Timeout }, scan = { scanned += it })
        assertThat(late.export()).isEqualTo(failed(ModemExportFailure.TIMEOUT))
        assertThat(scanned).hasSize(1)

        val scanError = BridgeModemBackupExporter(
            send = { CommandOutcome.Success("/d/x".toByteArray()) },
            scan = { throw IllegalStateException("no scanner") },
        )
        assertThat(scanError.export()).isEqualTo(ModemBackupExport.Done("/d/x"))
    }

    @Test
    fun aSendThatThrowsIsACopyFailure() = runTest {
        val exporter = BridgeModemBackupExporter(send = { throw IllegalStateException("closed") })
        assertThat(exporter.export()).isEqualTo(failed(ModemExportFailure.COPY_FAILED))
    }
}
