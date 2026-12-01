package dev.nightjar.mast.detection.analyzers.egress_observation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import org.junit.Test

/** Replay tests of the egress observation analyzer through the real lane. Synthetic apps and hosts only. */
class EgressObservationReplayTest {
    private val compiled = BundledAnalyzers.compile(
        STEM,
        mapOf(EgressObservationAnalyzer.ID to EgressObservationAnalyzer()),
    )

    @Test
    fun `every fixture replays through the real lane with its expected findings`() {
        val names = AnalyzerFixtures.dir(EgressObservationAnalyzer.ID).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "new_destinations",
            "same_host_two_apps",
            "carrier_privilege_app",
            "event_of_this_sim",
            "table_full",
            "low_confidence_events",
            "empty_destination",
            "privilege_without_package",
            "event_of_the_other_sim",
        )
        for (name in names) {
            val result = replayFixture(compiled, EgressObservationAnalyzer.ID, name)
            for (finding in result.findings) {
                assertThat(finding.signalClass).isEqualTo(SignalClass.CORROBORATION)
                assertThat(finding.incidentType).isEqualTo(IncidentType.INFO_ONLY)
            }
        }
    }

    @Test
    fun `a new destination names the app, the host and the cleartext mark`() {
        val findings = replayFixture(compiled, EgressObservationAnalyzer.ID, "new_destinations").findings
        assertThat(findings.first().tags).containsAtLeast(
            "uid:10234",
            "package:com.example.watched",
            "host:updates.example.com",
            "port:443",
            "protocol:tcp",
        )
        assertThat(findings.first().tags).doesNotContain(EgressObservationAnalyzer.CLEARTEXT_TAG)
        assertThat(findings.last().tags).containsAtLeast("port:80", EgressObservationAnalyzer.CLEARTEXT_TAG)
    }

    @Test
    fun `the 33rd app gives one table full finding`() {
        val findings = replayFixture(compiled, EgressObservationAnalyzer.ID, "table_full").findings
        assertThat(findings.last().tags).containsExactly(EgressObservationAnalyzer.TABLE_FULL_TAG)
        assertThat(findings.dropLast(1).none { EgressObservationAnalyzer.TABLE_FULL_TAG in it.tags }).isTrue()
    }

    @Test
    fun `a carrier privilege app names its rule source and signer mark`() {
        val finding = replayFixture(compiled, EgressObservationAnalyzer.ID, "carrier_privilege_app").findings.single()
        assertThat(finding.tags).containsExactly(
            "carrier_privilege:com.example.carrier",
            "rule_source:uicc_ara",
            EgressObservationAnalyzer.UNKNOWN_SIGNER_TAG,
        )
    }

    private companion object {
        const val STEM = "egress-observation"
    }
}
