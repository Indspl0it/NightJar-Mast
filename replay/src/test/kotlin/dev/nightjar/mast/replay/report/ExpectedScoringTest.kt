package dev.nightjar.mast.replay.report

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.report.ReportFixtures.HOUR_NS
import dev.nightjar.mast.replay.report.ReportFixtures.MINUTE_NS
import dev.nightjar.mast.replay.report.ReportFixtures.incident
import dev.nightjar.mast.replay.report.ReportFixtures.plain
import dev.nightjar.mast.replay.report.ReportFixtures.result
import org.junit.Assert.assertThrows
import org.junit.Test

class ExpectedScoringTest {

    private val expectedText = """
        {
          "incidents": [
            {"sim": 0, "type": "sim_id_asked", "verdict": "worth_a_look", "gatesFired": ["attach_window"]},
            {"sim": 1, "type": "forced_2g", "verdict": "likely_attack"}
          ],
          "maxWorthALookPerWeekPerSim": 2,
          "maxLikelyAttack": 1,
          "note": "unknown keys are ignored"
        }
    """.trimIndent()

    @Test
    fun anExpectedFileIsParsed() {
        val file = ExpectedScoring.parse(expectedText)

        assertThat(file.incidents).containsExactly(
            ExpectedIncident(0, "sim_id_asked", "worth_a_look", setOf("attach_window")),
            ExpectedIncident(1, "forced_2g", "likely_attack", emptySet()),
        ).inOrder()
        assertThat(file.maxWorthALookPerWeekPerSim).isEqualTo(2)
        assertThat(file.maxLikelyAttack).isEqualTo(1)
    }

    @Test
    fun anEmptyObjectExpectsNoIncidentsAndNoLimits() {
        assertThat(ExpectedScoring.parse("{}")).isEqualTo(ExpectedFile(emptyList(), null, null))
    }

    @Test
    fun invalidExpectedFilesAreRefusedWithTheReason() {
        val bad = listOf(
            "not json",
            "[]",
            "{\"incidents\": {}}",
            "{\"incidents\": [{\"type\": \"forced_2g\", \"verdict\": \"info\"}]}",
            "{\"incidents\": [{\"sim\": \"0\", \"type\": \"forced_2g\", \"verdict\": \"info\"}]}",
            "{\"incidents\": [{\"sim\": -2, \"type\": \"forced_2g\", \"verdict\": \"info\"}]}",
            "{\"incidents\": [{\"sim\": 0, \"type\": \"forced_3g\", \"verdict\": \"info\"}]}",
            "{\"incidents\": [{\"sim\": 0, \"type\": \"forced_2g\", \"verdict\": \"alarm\"}]}",
            "{\"incidents\": [{\"sim\": 0, \"type\": \"forced_2g\", \"verdict\": \"info\", \"gatesFired\": [\"no_gate\"]}]}",
            "{\"incidents\": [{\"sim\": 0, \"type\": \"forced_2g\", \"verdict\": \"info\", \"gatesFired\": \"attach_window\"}]}",
            "{\"maxLikelyAttack\": -1}",
            "{\"maxLikelyAttack\": 1.5}",
        )
        for (text in bad) {
            assertThrows(text, ExpectedFileException::class.java) { ExpectedScoring.parse(text) }
        }
    }

    @Test
    fun aReportWithExactlyTheExpectedIncidentsPasses() {
        val report = ReplayReport.of(
            result(
                plain(
                    incident(1, startNs = MINUTE_NS, gates = setOf(GateId.ATTACH_WINDOW)),
                    incident(2, startNs = 2 * MINUTE_NS, verdict = Verdict.LIKELY_ATTACK, sims = setOf(SimSlot(1)), type = IncidentType.FORCED_2G),
                ),
            ),
        )

        val score = ExpectedScoring.score(report, ExpectedScoring.parse(expectedText))

        assertThat(score.passed).isTrue()
        assertThat(score.truePositives).isEqualTo(2)
        assertThat(score.precision).isEqualTo(1.0)
        assertThat(score.recall).isEqualTo(1.0)
        assertThat(score.falsePositivesPerDay).containsExactly(0, 0.0, 1, 0.0)
    }

    @Test
    fun aMissingAnExtraOrADifferentGateFails() {
        // The gate differs, so the expected incident is missing and the actual one is unexpected.
        val report = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS, gates = setOf(GateId.COVERAGE_HOLE)))))
        val expected = ExpectedFile(listOf(ExpectedIncident(0, "sim_id_asked", "worth_a_look", setOf("attach_window"))), null, null)

        val score = ExpectedScoring.score(report, expected)

        assertThat(score.passed).isFalse()
        assertThat(score.truePositives).isEqualTo(0)
        assertThat(score.falsePositives).isEqualTo(1)
        assertThat(score.falseNegatives).isEqualTo(1)
        assertThat(score.precision).isEqualTo(0.0)
        assertThat(score.recall).isEqualTo(0.0)
        // One false positive in one hour is 24 per day.
        assertThat(checkNotNull(score.falsePositivesPerDay[0])).isWithin(1e-9).of(24.0)
    }

    @Test
    fun anUnexpectedInfoIncidentFailsButIsNoFalseAlarm() {
        val report = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS, verdict = Verdict.INFO))))

        val score = ExpectedScoring.score(report, ExpectedFile(emptyList(), null, null))

        assertThat(score.passed).isFalse()
        assertThat(score.unexpected).hasSize(1)
        assertThat(score.falsePositives).isEqualTo(0)
        assertThat(score.precision).isNull()
        assertThat(score.recall).isNull()
    }

    @Test
    fun oneActualIncidentMatchesOneExpectedIncidentOnly() {
        val report = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS))))
        val want = ExpectedIncident(0, "sim_id_asked", "worth_a_look", emptySet())

        val score = ExpectedScoring.score(report, ExpectedFile(listOf(want, want), null, null))

        assertThat(score.truePositives).isEqualTo(1)
        assertThat(score.missing).containsExactly(want)
    }

    @Test
    fun aBothSimsIncidentMatchesAnExpectedIncidentOfEitherSim() {
        val both = incident(1, startNs = MINUTE_NS, sims = setOf(SimSlot(0), SimSlot(1)))
        val report = ReplayReport.of(result(plain(both)))

        val score = ExpectedScoring.score(report, ExpectedFile(listOf(ExpectedIncident(1, "sim_id_asked", "worth_a_look", emptySet())), null, null))

        assertThat(score.passed).isTrue()
    }

    @Test
    fun theLimitsAreChecked() {
        val day = 24 * HOUR_NS
        val report = ReplayReport.of(
            result(
                plain(
                    incident(1, startNs = 0L),
                    incident(2, startNs = day),
                    incident(3, startNs = 2 * day),
                    incident(4, startNs = 3 * day, verdict = Verdict.LIKELY_ATTACK),
                    incident(5, startNs = 4 * day, verdict = Verdict.LIKELY_ATTACK),
                ),
                lastNs = 5 * day,
            ),
        )
        val expected = ExpectedFile(emptyList(), maxWorthALookPerWeekPerSim = 2, maxLikelyAttack = 1)

        val score = ExpectedScoring.score(report, expected)

        assertThat(score.limitViolations).containsExactly(
            "The replay has 2 Threat incidents. The limit is 1.",
            "SIM slot 0 has 3 Suspicious incidents in 7 days. The limit is 2.",
        ).inOrder()
    }

    @Test
    fun theWorthALookWindowIsSevenDays() {
        val week = ExpectedScoring.WEEK_MS
        assertThat(ExpectedScoring.mostInWindow(emptyList(), week)).isEqualTo(0)
        assertThat(ExpectedScoring.mostInWindow(listOf(0L, week - 1, week, 2 * week), week)).isEqualTo(2)
        assertThat(ExpectedScoring.mostInWindow(listOf(5L, 5L, 5L), week)).isEqualTo(3)
    }

    @Test
    fun withoutAKnownReplayTimeTheRateIsUnknown() {
        val report = ReplayReport.of(result(plain(incident(1, startNs = MINUTE_NS)), firstNs = null, lastNs = null))

        val score = ExpectedScoring.score(report, ExpectedFile(emptyList(), null, null))

        assertThat(score.falsePositivesPerDay).containsExactly(0, null)
    }
}
