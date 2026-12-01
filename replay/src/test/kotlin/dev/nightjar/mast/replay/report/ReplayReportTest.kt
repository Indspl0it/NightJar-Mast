package dev.nightjar.mast.replay.report

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.AnalyzerRun
import dev.nightjar.mast.replay.report.ReportFixtures.HOUR_NS
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import dev.nightjar.mast.replay.report.ReportFixtures.WALL_MS
import dev.nightjar.mast.replay.report.ReportFixtures.finding
import dev.nightjar.mast.replay.report.ReportFixtures.incident
import dev.nightjar.mast.replay.report.ReportFixtures.plain
import dev.nightjar.mast.replay.report.ReportFixtures.result
import org.junit.Assert.assertThrows
import org.junit.Test

class ReplayReportTest {

    @Test
    fun eachIncidentListsSimClusterTypeVerdictGatesSignalsCountAndRange() {
        val sim = SimSlot(1)
        val i = incident(
            id = 7,
            startNs = 5 * MINUTE_NS,
            verdict = Verdict.WORTH_A_LOOK,
            sims = setOf(sim),
            gates = setOf(GateId.COVERAGE_HOLE, GateId.ATTACH_WINDOW),
            signals = listOf(finding(sim, signal = "b_signal"), finding(sim, signal = "a_signal"), finding(sim, signal = "a_signal")),
            foldCount = 3,
        )

        val report = ReplayReport.of(result(plain(i)))

        val line = report.incidents.single()
        assertThat(line.sims).containsExactly(1)
        assertThat(line.cluster).isEqualTo("cluster_1")
        assertThat(line.type).isEqualTo(IncidentType.SIM_ID_REQUESTED.key)
        assertThat(line.verdict).isEqualTo("worth_a_look")
        assertThat(line.gates).containsExactly("attach_window", "coverage_hole").inOrder()
        assertThat(line.signals).containsExactly("imsi_catcher:a_signal", "imsi_catcher:b_signal").inOrder()
        assertThat(line.count).isEqualTo(3)
        assertThat(line.range).isEqualTo(ReportRange(WALL_MS + 300_000L, WALL_MS + 360_000L, 5 * MINUTE_NS, 6 * MINUTE_NS))
    }

    @Test
    fun theReportListsTheFindingsOfEachAnalyzerVersion() {
        val runs = listOf(AnalyzerRun("zeta", 2, "bundled", 0L), AnalyzerRun("alpha", 4, "archive", 9L))

        val report = ReplayReport.of(result(emptyList(), analyzers = runs))

        assertThat(report.analyzers).containsExactly(
            ReportAnalyzer("alpha", 4, "archive", 9L),
            ReportAnalyzer("zeta", 2, "bundled", 0L),
        ).inOrder()
    }

    @Test
    fun incidentsAreSortedByStartTime() {
        val report = ReplayReport.of(result(plain(incident(2, startNs = 10 * MINUTE_NS), incident(1, startNs = MINUTE_NS))))

        assertThat(report.incidents.map { it.range.startNs }).containsExactly(MINUTE_NS, 10 * MINUTE_NS).inOrder()
    }

    @Test
    fun aDeviceIncidentListsTheDeviceSlot() {
        val device = incident(1, startNs = 0L, sims = setOf(SimSlot.DEVICE))

        val line = ReplayReport.of(result(plain(device))).incidents.single()

        assertThat(line.sims).containsExactly(-1)
    }

    @Test
    fun replayedDaysComeFromTheEventTimes() {
        assertThat(ReplayReport.of(result(emptyList(), firstNs = 0L, lastNs = 24 * HOUR_NS)).days).isWithin(1e-9).of(1.0)
        assertThat(ReplayReport.of(result(emptyList(), firstNs = null, lastNs = null)).days).isNull()
        assertThat(ReplayReport.of(result(emptyList(), firstNs = 5L, lastNs = 5L)).days).isNull()
    }

    @Test
    fun aReportRoundTripsThroughJson() {
        val i = incident(7, startNs = MINUTE_NS, gates = setOf(GateId.ATTACH_WINDOW))
        val report = ReplayReport.of(result(plain(i, incident(8, startNs = 2 * MINUTE_NS))))
        val expected = ExpectedFile(listOf(ExpectedIncident(0, "sim_id_asked", "worth_a_look", setOf("attach_window"))), 5, 0)
        val scored = ExpectedScoring.scored(report, expected)

        val back = ReportJson.decode(ReportJson.encode(scored))

        assertThat(back).isEqualTo(scored)
    }

    @Test
    fun aReportOfAnotherFormatOrBrokenTextIsRefused() {
        assertThrows(ReportFormatException::class.java) { ReportJson.decode("{\"format\": 2}") }
        assertThrows(ReportFormatException::class.java) { ReportJson.decode("not json") }
        assertThrows(ReportFormatException::class.java) { ReportJson.decode("[]") }
        assertThrows(ReportFormatException::class.java) {
            ReportJson.decode("{\"format\": 1, \"eventsReplayed\": 1, \"incidents\": [{\"sims\": [0]}]}")
        }
    }

    @Test
    fun anEmptyReportRoundTrips() {
        val report = ReplayReport(emptyList(), emptyList(), 0L, null, null, emptyList())

        assertThat(ReportJson.decode(ReportJson.encode(report))).isEqualTo(report)
    }
}
