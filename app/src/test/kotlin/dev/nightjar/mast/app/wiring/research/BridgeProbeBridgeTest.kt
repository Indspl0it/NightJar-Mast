package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.research.probe.ProbeCommand
import dev.nightjar.mast.research.probe.ProbeStep
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ProbeReport
import nightjar.contract.v1.QdbDigest
import okio.ByteString.Companion.encodeUtf8
import org.junit.Test
import kotlin.test.assertFailsWith

class BridgeProbeBridgeTest {

    private val report = ProbeReport(
        chipset = "sm8750",
        qrtr_services = listOf(
            ProbeReport.QrtrService(service = 3, version = 1, node = 0, port = 10),
            ProbeReport.QrtrService(service = 1, version = 1, node = 0, port = 11),
        ),
        diag_reachable = true,
        ota_plaintext = false,
        ext_build_id = "MPSS.TEST.1.0",
        efs_readable = true,
        efs_writable_nonmutating = false,
        iradio_version = "3.0",
        oem_ril_ids = listOf(7, 2),
        sim_count = 2,
        qdbs = listOf(QdbDigest()),
    )

    private fun TestScope.bridge(outcome: () -> CommandOutcome, calls: MutableList<Long>, now: () -> Long = { 0L }) =
        BridgeProbeBridge(
            probe = { timeout ->
                calls += timeout
                outcome()
            },
            scope = backgroundScope,
            monotonicMs = now,
        )

    @Test
    fun everyStepOfOneRunReadsTheSameSingleProbe() = runTest {
        val calls = mutableListOf<Long>()
        val probe = bridge({ CommandOutcome.Success(ProbeReport.ADAPTER.encode(report)) }, calls)

        val answers = ProbeStep.entries.associateWith { probe.query(ProbeCommand.of(it)) }

        assertThat(calls).containsExactly(BridgeProbeBridge.PROBE_TIMEOUT_MS)
        assertThat(answers.getValue(ProbeStep.QRTR_SERVICES).found).isTrue()
        assertThat(answers.getValue(ProbeStep.QRTR_SERVICES).facts)
            .containsEntry("qrtr_services", "1,3")
        assertThat(answers.getValue(ProbeStep.DIAG_REACH).facts).containsEntry("modem_build", "MPSS.TEST.1.0")
        assertThat(answers.getValue(ProbeStep.EFS_TREE).found).isTrue()
        assertThat(answers.getValue(ProbeStep.OEM_RIL).facts).containsEntry("oem_ril_ids", "2,7")
        assertThat(answers.getValue(ProbeStep.IRADIO_VERSION).facts).containsEntry("iradio_version", "3.0")
    }

    @Test
    fun theBridgeOtaFlagFalseMeansNotKnownNeverEncrypted() = runTest {
        val probe = bridge({ CommandOutcome.Success(ProbeReport.ADAPTER.encode(report)) }, mutableListOf())

        val answer = probe.query(ProbeCommand.CHECK_OTA_LOG_ENCRYPTION)

        assertThat(answer.found).isFalse()
        assertThat(answer.facts).containsExactly("ota_log", "not_known")
        assertThat(answer.capabilities.single().available).isFalse()
    }

    @Test
    fun aRefusedProbeFailsTheStepWithTheBridgeCode() = runTest {
        val probe = bridge({ CommandOutcome.Refused(RefuseReason.entries.first(), "research_mode_off") }, mutableListOf())

        val error = assertFailsWith<ProbeUnavailableException> { probe.query(ProbeCommand.LIST_QRTR_SERVICES) }

        assertThat(error.code).isEqualTo("research_mode_off")
    }

    @Test
    fun aPayloadThatIsNotAReportFailsTheStep() = runTest {
        val probe = bridge({ CommandOutcome.Success("not a report \u0000ÿ".encodeUtf8().toByteArray()) }, mutableListOf())

        val error = assertFailsWith<ProbeUnavailableException> { probe.query(ProbeCommand.LIST_QRTR_SERVICES) }

        assertThat(error.code).isEqualTo(BridgeProbeBridge.CODE_BAD_REPORT)
    }

    @Test
    fun aNewRunAfterTheReuseWindowProbesAgain() = runTest {
        val calls = mutableListOf<Long>()
        var clock = 0L
        val probe = bridge({ CommandOutcome.Success(ProbeReport.ADAPTER.encode(report)) }, calls, now = { clock })

        probe.query(ProbeCommand.LIST_QRTR_SERVICES)
        clock += BridgeProbeBridge.REPORT_REUSE_MS - 1
        probe.query(ProbeCommand.DIAG_VERSION_QUERY)
        assertThat(calls).hasSize(1)

        clock += 2
        probe.query(ProbeCommand.LIST_QRTR_SERVICES)
        assertThat(calls).hasSize(2)
    }

    @Test
    fun noProbeCommandIsAWrite() {
        assertThat(ProbeCommand.entries.none { it.isWrite }).isTrue()
    }
}
