package dev.nightjar.mast.recorder.replay.runner

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import okio.Buffer
import okio.ByteString.Companion.toByteString
import org.junit.Test
import kotlin.test.assertFailsWith

/** The saved progress: round trip, bad bytes and the segment plan. */
class ReplayCheckpointTest {
    private val range = ReplayRange(T0, T0 + 24 * HOUR_MS, sims = setOf(1, 0))

    private fun fullCheckpoint(): ReplayCheckpoint {
        val first = finding(sim = 0)
        val second = finding(signalKey = "network_downgrade", sim = 1, analyzerId = "network_downgrade")
        val summary = ReplaySummary()
            .plus(
                ReplaySegmentResult(
                    findings = listOf(first, second),
                    incidents = listOf(
                        incident(1, Verdict.INFO, listOf(first)),
                        incident(2, Verdict.WORTH_A_LOOK, listOf(second)),
                    ),
                    analyzers = listOf(
                        ReplayAnalyzerRun("null_cipher", 1, "installed", 1),
                        ReplayAnalyzerRun("network_downgrade", 4, "archive", 1),
                    ),
                    eventsRead = 20,
                    eventsReplayed = 18,
                    eventsUndecodable = 2,
                ),
            )
            .plus(
                ReplaySegmentResult(
                    findings = emptyList(),
                    incidents = emptyList(),
                    analyzers = emptyList(),
                    eventsRead = 1,
                    eventsReplayed = 0,
                    eventsUndecodable = 1,
                    findingsDropped = 3,
                    problems = listOf("The analyzer \"x\" did not load.\n"),
                ),
            )
        return ReplayCheckpoint(
            range = range,
            analyzers = listOf(ReplayAnalyzer("null_cipher"), ReplayAnalyzer("network_downgrade", 4)),
            boundaries = listOf(T0, T0 + 10 * HOUR_MS, T0 + 24 * HOUR_MS),
            nextSegment = 1,
            summary = summary,
        )
    }

    @Test
    fun `a checkpoint reads back equal to what was saved`() {
        val checkpoint = fullCheckpoint()
        assertThat(ReplayCheckpoint.decode(checkpoint.encode())).isEqualTo(checkpoint)

        val fresh = ReplayCheckpoint(ReplayRange(0, 0), emptyList())
        assertThat(ReplayCheckpoint.decode(fresh.encode())).isEqualTo(fresh)
        assertThat(fresh.segmentCount).isEqualTo(0)
    }

    @Test
    fun `bytes that are not a whole checkpoint read as null`() {
        val good = fullCheckpoint().encode()
        assertThat(ReplayCheckpoint.decode(good.substring(0, good.size - 1))).isNull()
        assertThat(ReplayCheckpoint.decode(Buffer().write(good).writeByte(0).readByteString())).isNull()
        assertThat(ReplayCheckpoint.decode(ByteArray(0).toByteString())).isNull()
        val wrongMagic = good.toByteArray().also { it[0] = 0 }.toByteString()
        assertThat(ReplayCheckpoint.decode(wrongMagic)).isNull()
        val wrongFormat = good.toByteArray().also { it[4] = 9 }.toByteString()
        assertThat(ReplayCheckpoint.decode(wrongFormat)).isNull()
        // A range that ends before it starts breaks a rule and reads as null, not as an error.
        // The start is bytes 5 to 12: set it to 10, after the end at 0.
        val fresh = ReplayCheckpoint(ReplayRange(0, 0), emptyList()).encode().toByteArray()
        assertThat(ReplayCheckpoint.decode(fresh.toByteString())).isNotNull()
        fresh[12] = 10
        assertThat(ReplayCheckpoint.decode(fresh.toByteString())).isNull()
        // A count above its limit reads as null before anything is allocated.
        val hugeSims = Buffer().writeInt(0x4E4A5250).writeByte(1).writeLong(0).writeLong(5).writeInt(Int.MAX_VALUE)
            .readByteString()
        assertThat(ReplayCheckpoint.decode(hugeSims)).isNull()
        assertThat(ReplayCheckpoint.decode(ByteArray(5 * 1024 * 1024).toByteString())).isNull()
    }

    @Test
    fun `a checkpoint rejects limits that go down or a next segment outside the run`() {
        assertFailsWith<IllegalArgumentException> {
            ReplayCheckpoint(range, emptyList(), boundaries = listOf(T0 + 5, T0))
        }
        assertFailsWith<IllegalArgumentException> {
            ReplayCheckpoint(range, emptyList(), boundaries = listOf(T0, T0 + 5), nextSegment = 2)
        }
        assertFailsWith<IllegalArgumentException> {
            ReplayCheckpoint(range, emptyList(), boundaries = listOf(T0))
        }
        assertFailsWith<IllegalArgumentException> { ReplayCheckpoint(range, emptyList(), nextSegment = 1) }
    }

    @Test
    fun `the plan cuts one segment per boot in first-event order`() {
        val boots = listOf(
            RecordedBoot("b", T0 + 10 * HOUR_MS),
            RecordedBoot("a", T0 - HOUR_MS), // Started before the range: its events start the first segment.
            RecordedBoot("b", T0 + 10 * HOUR_MS), // A duplicate row counts once.
            RecordedBoot("c", T0 + 10 * HOUR_MS), // Starts at the same time as b: joins b's segment.
            RecordedBoot("d", T0 + 30 * HOUR_MS), // After the range end: no limit.
        )
        assertThat(ReplayCheckpoint.plan(range, boots))
            .containsExactly(T0, T0 + 10 * HOUR_MS, T0 + 24 * HOUR_MS).inOrder()
    }

    @Test
    fun `a range without boots is one segment and an empty range is one empty segment`() {
        assertThat(ReplayCheckpoint.plan(range, emptyList())).containsExactly(range.fromMs, range.toMs).inOrder()
        val empty = ReplayRange(T0, T0)
        assertThat(ReplayCheckpoint.plan(empty, listOf(RecordedBoot("a", T0)))).containsExactly(T0, T0).inOrder()
    }

    @Test
    fun `more boots than the segment limit share segments`() {
        val wide = ReplayRange(0, 10_000_000)
        val boots = (0 until 5_000).map { RecordedBoot("boot-$it", it * 1_000L) }
        val limits = ReplayCheckpoint.plan(wide, boots)
        assertThat(limits.size - 1).isAtMost(ReplayCheckpoint.MAX_SEGMENTS)
        assertThat(limits.first()).isEqualTo(0L)
        assertThat(limits.last()).isEqualTo(10_000_000L)
        assertThat(limits.zipWithNext().all { (a, b) -> a < b }).isTrue()
        // The plan is a valid checkpoint.
        ReplayCheckpoint(wide, emptyList(), boundaries = limits)
    }

    @Test
    fun `segment ranges keep the SIM selection of the run`() {
        val checkpoint = fullCheckpoint()
        assertThat(checkpoint.segmentCount).isEqualTo(2)
        assertThat(checkpoint.segment(1)).isEqualTo(ReplayRange(T0 + 10 * HOUR_MS, T0 + 24 * HOUR_MS, setOf(0, 1)))
    }

    @Test
    fun `an unknown verdict code in the summary reads as null`() {
        // A summary with one signal count: change its verdict code to 7.
        val checkpoint = ReplayCheckpoint(
            range = ReplayRange(0, 1),
            analyzers = emptyList(),
            summary = ReplaySummary(signals = mapOf(SignalVerdictKey("s", 0, Verdict.INFO) to 1L)),
        )
        val bytes = checkpoint.encode().toByteArray()
        // The signal entry ends with: UTF "s" (3 bytes), sim (4), verdict code (4), count (8), then
        // signalsDropped (8), problem count (4), problemsDropped (8).
        val codeAt = bytes.size - 8 - 4 - 8 - 8 - 4
        assertThat(bytes[codeAt + 3]).isEqualTo(0.toByte())
        bytes[codeAt + 3] = 7
        assertThat(ReplayCheckpoint.decode(bytes.toByteString())).isNull()
    }
}
