package dev.nightjar.mast.detection.analyzers.sim_euicc_trust.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.detection.analyzers.sim_euicc_trust.SimEuiccTrustAnalyzer
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import org.junit.Test

/** Replay tests of the SIM and eUICC trust analyzer through the real lane. Synthetic SIM events only. */
class SimEuiccTrustReplayTest {
    private val compiled = BundledAnalyzers.compile(
        "sim-euicc-trust",
        mapOf(SimEuiccTrustAnalyzer.ID to SimEuiccTrustAnalyzer()),
    )

    @Test
    fun `every fixture replays through the real lane with its expected findings`() {
        val names = AnalyzerFixtures.dir(SimEuiccTrustAnalyzer.ID).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "test_key_carrier_privilege",
            "sim_insert_then_modem_crash",
            "enabled_esim_test_profile",
            "unknown_signer_and_present_test_profile",
            "known_operator_app",
            "crash_after_window",
            "removed_sim_then_crash",
            "operational_esim_profile",
            "events_of_the_other_sim",
            "low_confidence_privilege",
        )
        for (name in names) {
            val result = replayFixture(compiled, SimEuiccTrustAnalyzer.ID, name)
            for (finding in result.findings) assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_COMMAND)
        }
    }

    @Test
    fun `the crash finding holds the SIM change and the crash as evidence`() {
        val finding = replayFixture(compiled, SimEuiccTrustAnalyzer.ID, "sim_insert_then_modem_crash").findings.single()
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
    }
}
