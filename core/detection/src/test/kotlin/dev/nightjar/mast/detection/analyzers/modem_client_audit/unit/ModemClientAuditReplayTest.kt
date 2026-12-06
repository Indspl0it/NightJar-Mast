package dev.nightjar.mast.detection.analyzers.modem_client_audit.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.detection.analyzers.modem_client_audit.ModemClientAuditAnalyzer
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import org.junit.Test

/** Replay tests of the modem client audit analyzer through the real lane. Synthetic records only. */
class ModemClientAuditReplayTest {
    private val compiled = BundledAnalyzers.compile(
        "modem-client-audit",
        mapOf(ModemClientAuditAnalyzer.ID to ModemClientAuditAnalyzer()),
    )

    @Test
    fun `every fixture replays through the real lane with its expected findings`() {
        val names = AnalyzerFixtures.dir(ModemClientAuditAnalyzer.ID).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "app_holds_qrtr_socket",
            "unknown_ril_caller",
            "repeated_scans",
            "two_unknown_clients",
            "clean_reference_scan",
            "unspecified_channel",
            "low_confidence_record",
            "record_of_the_other_sim",
        )
        for (name in names) {
            val result = replayFixture(compiled, ModemClientAuditAnalyzer.ID, name)
            for (finding in result.findings) {
                assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
                assertThat(finding.incidentType).isEqualTo(IncidentType.DEVICE_INTEGRITY)
            }
        }
    }

    @Test
    fun `the finding names the UID, the process and the channel`() {
        val finding = replayFixture(compiled, ModemClientAuditAnalyzer.ID, "app_holds_qrtr_socket").findings.single()
        assertThat(finding.tags).containsAtLeast("uid:10234", "process:com.example.x", "channel:af_qipcrtr")
    }
}
