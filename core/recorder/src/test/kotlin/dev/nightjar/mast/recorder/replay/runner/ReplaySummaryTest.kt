package dev.nightjar.mast.recorder.replay.runner

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import org.junit.Test
import kotlin.test.assertFailsWith

/** Replay totals: signal counts, bounds, saturation and the JSON text. */
class ReplaySummaryTest {
    private fun segment(
        incidents: List<Incident> = emptyList(),
        analyzers: List<ReplayAnalyzerRun> = emptyList(),
        problems: List<String> = emptyList(),
        eventsRead: Long = 0,
    ) = ReplaySegmentResult(
        findings = incidents.flatMap { it.signals },
        incidents = incidents,
        analyzers = analyzers,
        eventsRead = eventsRead,
        eventsReplayed = 0,
        eventsUndecodable = 0,
        problems = problems,
    )

    @Test
    fun `an incident counts once per signal and SIM`() {
        val incident = incident(
            1,
            Verdict.WORTH_A_LOOK,
            listOf(
                finding(signalKey = "null_cipher", sim = 0),
                finding(signalKey = "null_cipher", sim = 0, tsEpochMs = T0 + 1),
                finding(signalKey = "null_cipher", sim = 1),
            ),
        )
        val summary = ReplaySummary().plus(segment(listOf(incident))).plus(segment(listOf(incident)))
        assertThat(summary.signals).containsExactly(
            SignalVerdictKey("null_cipher", 0, Verdict.WORTH_A_LOOK), 2L,
            SignalVerdictKey("null_cipher", 1, Verdict.WORTH_A_LOOK), 2L,
        )
        assertThat(summary.segmentsDone).isEqualTo(2)
        assertThat(summary.incidents).isEqualTo(2L)
        assertThat(summary.findings).isEqualTo(6L)
    }

    @Test
    fun `analyzer totals add up per ID and version and keep the first origin`() {
        val summary = ReplaySummary()
            .plus(segment(analyzers = listOf(ReplayAnalyzerRun("a", 1, "installed", 2), ReplayAnalyzerRun("a", 2, "archive", 1))))
            .plus(segment(analyzers = listOf(ReplayAnalyzerRun("a", 1, "other", 3))))
        assertThat(summary.analyzers).containsExactly(
            "a" to 1, AnalyzerTotal("installed", 5),
            "a" to 2, AnalyzerTotal("archive", 1),
        )
    }

    @Test
    fun `maps and lists stay bounded and count what they drop`() {
        val manyAnalyzers = (0..ReplaySummary.MAX_ANALYZERS).map { ReplayAnalyzerRun("a$it", 1, "installed", 0) }
        val manyProblems = (0..ReplaySummary.MAX_PROBLEMS + 1).map { "problem $it" } + "problem 0"
        val summary = ReplaySummary().plus(segment(analyzers = manyAnalyzers, problems = manyProblems))
        assertThat(summary.analyzers).hasSize(ReplaySummary.MAX_ANALYZERS)
        assertThat(summary.analyzersDropped).isEqualTo(1L)
        assertThat(summary.problems).hasSize(ReplaySummary.MAX_PROBLEMS)
        // Two new texts did not fit; the repeated text is not a new problem.
        assertThat(summary.problemsDropped).isEqualTo(2L)

        val incidents = (0..ReplaySummary.MAX_SIGNALS).map {
            incident(it.toLong() + 1, Verdict.INFO, listOf(finding(signalKey = "s$it")))
        }
        val signals = ReplaySummary().plus(segment(incidents))
        assertThat(signals.signals).hasSize(ReplaySummary.MAX_SIGNALS)
        assertThat(signals.signalsDropped).isEqualTo(1L)
    }

    @Test
    fun `counts saturate instead of overflowing`() {
        val summary = ReplaySummary(eventsRead = Long.MAX_VALUE - 1).plus(segment(eventsRead = 10))
        assertThat(summary.eventsRead).isEqualTo(Long.MAX_VALUE)
        val segments = ReplaySummary(segmentsDone = Int.MAX_VALUE).plus(segment())
        assertThat(segments.segmentsDone).isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun `long text is cut without splitting a character`() {
        val emoji = "📡"
        val text = "x".repeat(ReplaySummary.MAX_TEXT_CHARS - 1) + emoji
        val clipped = ReplaySummary.clip(text)
        assertThat(clipped).isEqualTo("x".repeat(ReplaySummary.MAX_TEXT_CHARS - 1))
        assertThat(ReplaySummary.clip("short")).isEqualTo("short")
        assertThat(ReplaySummary.clip("y".repeat(2_000))).hasLength(ReplaySummary.MAX_TEXT_CHARS)
    }

    @Test
    fun `the JSON text escapes quotes, backslashes and control characters`() {
        assertThat(ReplaySummary.jsonString("a\"b\\c\nd\te\u0001f "))
            .isEqualTo("\"a\\\"b\\\\c\\nd\\te\\u0001f\\u2028\"")
    }

    @Test
    fun `the summary JSON lists totals in a stable order with the error last`() {
        val summary = ReplaySummary().plus(
            segment(
                incidents = listOf(
                    incident(1, Verdict.LIKELY_ATTACK, listOf(finding(signalKey = "b", sim = 1))),
                    incident(2, Verdict.INFO, listOf(finding(signalKey = "a", sim = 0))),
                ),
                analyzers = listOf(ReplayAnalyzerRun("z", 1, "installed", 1), ReplayAnalyzerRun("a", 1, "installed", 1)),
                eventsRead = 5,
            ),
        )
        assertThat(summary.toJson(segmentsTotal = 4, error = "stop")).isEqualTo(
            "{\"segments_done\":1,\"segments_total\":4,\"events_read\":5,\"events_replayed\":0," +
                "\"events_undecodable\":0,\"findings\":2,\"findings_dropped\":0,\"incidents\":2," +
                "\"analyzers\":[{\"id\":\"a\",\"version\":1,\"origin\":\"installed\",\"findings\":1}," +
                "{\"id\":\"z\",\"version\":1,\"origin\":\"installed\",\"findings\":1}],\"analyzers_dropped\":0," +
                "\"signals\":[{\"signal\":\"a\",\"sim\":0,\"verdict\":\"info\",\"incidents\":1}," +
                "{\"signal\":\"b\",\"sim\":1,\"verdict\":\"likely_attack\",\"incidents\":1}],\"signals_dropped\":0," +
                "\"problems\":[],\"problems_dropped\":0,\"error\":\"stop\"}",
        )
    }

    @Test
    fun `the requested analyzers list says installed or archive`() {
        assertThat(ReplaySummary.analyzersJson(emptyList())).isEqualTo("[]")
        assertThat(ReplaySummary.analyzersJson(listOf(ReplayAnalyzer("a"), ReplayAnalyzer("b", 2)))).isEqualTo(
            "[{\"id\":\"a\",\"version\":null,\"origin\":\"installed\"},{\"id\":\"b\",\"version\":2,\"origin\":\"archive\"}]",
        )
    }

    @Test
    fun `a request rejects bad analyzer IDs, versions and repeated analyzers`() {
        assertFailsWith<IllegalArgumentException> { ReplayAnalyzer("Bad-ID") }
        assertFailsWith<IllegalArgumentException> { ReplayAnalyzer("a", 0) }
        assertFailsWith<IllegalArgumentException> {
            ReplayRequest(ReplayRangeOf.day, listOf(ReplayAnalyzer("a"), ReplayAnalyzer("a", 2)))
        }
        assertFailsWith<IllegalArgumentException> {
            ReplayRequest(ReplayRangeOf.day, (0..ReplayRequest.MAX_ANALYZERS).map { ReplayAnalyzer("a$it") })
        }
    }

    @Test
    fun `progress percent stays between 0 and 100`() {
        assertThat(ReplayProgress(1, 0, 0, 0, 0).percent).isEqualTo(0)
        assertThat(ReplayProgress(1, 1, 3, 0, 0).percent).isEqualTo(33)
        assertThat(ReplayProgress(1, 3, 3, 0, 0).percent).isEqualTo(100)
        assertThat(ReplayProgress(1, Int.MAX_VALUE, 1, 0, 0).percent).isEqualTo(100)
    }

    @Test
    fun `the job result follows the runner outcome`() {
        assertThat(ReplayWork.result(ReplayOutcome.COMPLETE)).isEqualTo(ReplayWork.Decision.SUCCESS)
        assertThat(ReplayWork.result(ReplayOutcome.CANCELLED)).isEqualTo(ReplayWork.Decision.SUCCESS)
        assertThat(ReplayWork.result(ReplayOutcome.RETRY)).isEqualTo(ReplayWork.Decision.RETRY)
        assertThat(ReplayWork.result(ReplayOutcome.FAILED)).isEqualTo(ReplayWork.Decision.FAILURE)
        assertThat(ReplayWork.result(ReplayOutcome.MISSING)).isEqualTo(ReplayWork.Decision.FAILURE)
        assertThat(ReplayWork.workName(7)).isEqualTo("nightjar-replay-7")
    }

    private object ReplayRangeOf {
        val day = ReplayRange(T0, T0 + 24 * HOUR_MS)
    }
}
