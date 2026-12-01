package dev.nightjar.mast.replay.report

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.AnalyzerRun
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import dev.nightjar.mast.replay.report.ReportFixtures.incident
import dev.nightjar.mast.replay.report.ReportFixtures.plain
import dev.nightjar.mast.replay.report.ReportFixtures.result
import org.junit.Test

class ReportDiffTest {

    @Test
    fun aReportIsTheSameAsItself() {
        val report = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS))))

        assertThat(ReportDiff.diff(report, report).same).isTrue()
    }

    @Test
    fun aChangedVerdictAndGatesAreListedByName() {
        val a = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS))))
        val b = ReplayReport.of(
            result(plain(incident(9, startNs = MINUTE_NS + 1, verdict = Verdict.LIKELY_ATTACK, gates = setOf(GateId.ATTACH_WINDOW)))),
        )

        val diff = ReportDiff.diff(a, b)

        assertThat(diff.onlyA).isEmpty()
        assertThat(diff.onlyB).isEmpty()
        assertThat(diff.changed.single().changes).containsExactly("gates", "range", "verdict").inOrder()
    }

    @Test
    fun incidentsThatDoNotOverlapOrAreOnAnotherSimAreNew() {
        val a = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS), incident(2, startNs = 30 * MINUTE_NS))))
        val b = ReplayReport.of(
            result(plain(incident(3, startNs = 10 * MINUTE_NS), incident(4, startNs = 30 * MINUTE_NS, sims = setOf(SimSlot(1))))),
        )

        val diff = ReportDiff.diff(a, b)

        assertThat(diff.onlyA.map { it.range.startNs }).containsExactly(MINUTE_NS, 30 * MINUTE_NS).inOrder()
        assertThat(diff.onlyB.map { it.range.startNs }).containsExactly(10 * MINUTE_NS, 30 * MINUTE_NS).inOrder()
        assertThat(diff.same).isFalse()
    }

    @Test
    fun oneIncidentPairsWithOneOtherOnly() {
        val a = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS))))
        val b = ReplayReport.of(result(plain(incident(2, startNs = MINUTE_NS), incident(3, startNs = MINUTE_NS + 10))))

        val diff = ReportDiff.diff(a, b)

        assertThat(diff.changed).isEmpty()
        assertThat(diff.onlyB).hasSize(1)
    }

    @Test
    fun analyzerVersionsAndFindingCountsAreCompared() {
        val a = ReplayReport.of(
            result(emptyList(), analyzers = listOf(AnalyzerRun("same", 1, "bundled", 2L), AnalyzerRun("old", 1, "bundled", 5L), AnalyzerRun("gone", 1, "bundled", 1L))),
        )
        val b = ReplayReport.of(
            result(emptyList(), analyzers = listOf(AnalyzerRun("same", 1, "bundled", 2L), AnalyzerRun("old", 2, "archive", 3L), AnalyzerRun("new", 1, "bundled", 4L))),
        )

        val diff = ReportDiff.diff(a, b)

        assertThat(diff.analyzers).containsExactly(
            AnalyzerDelta("gone", 1, null, 1L, 0L),
            AnalyzerDelta("new", null, 1, 0L, 4L),
            AnalyzerDelta("old", 1, 2, 5L, 3L),
        ).inOrder()
    }
}
