package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzerRun
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.ReplayProgress
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.VersionOrigin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RecorderResearchReplayRunnerTest {

    private val bundled = AnalyzerVersion("downgrade_watch", "Downgrade watch", "3", VersionOrigin.BUNDLED)

    private class RecordingPipeline(private val loads: Boolean = true) : ReplayPipeline {
        val calls = mutableListOf<Pair<ReplayRange, List<ReplayAnalyzer>>>()

        override suspend fun replay(range: ReplayRange, analyzers: List<ReplayAnalyzer>): ReplaySegmentResult {
            calls += range to analyzers
            return ReplaySegmentResult(
                findings = emptyList(),
                incidents = emptyList(),
                analyzers = if (loads) analyzers.map { ReplayAnalyzerRun(it.id, 3, "installed", 0) } else emptyList(),
                eventsRead = 0,
                eventsReplayed = 0,
                eventsUndecodable = 0,
                problems = if (loads) emptyList() else listOf("Analyzer downgrade_watch is not installed or did not load."),
            )
        }
    }

    private fun runner(pipeline: ReplayPipeline, boots: List<RecordedBoot> = emptyList(), now: Long = 10_000L) =
        RecorderResearchReplayRunner(
            pipeline = pipeline,
            boots = { boots },
            titleOf = { it.reason },
            nowMs = { now },
        )

    @Test
    fun aRecorderRangeRunsEachVersionOverEveryBootSegment() = runTest {
        val pipeline = RecordingPipeline()
        val boots = listOf(RecordedBoot("a", 1_000L), RecordedBoot("b", 5_000L))
        val request = ReplayRequest(ReplaySource.RecorderRange(1_000L, 9_000L), listOf(bundled))

        val steps = runner(pipeline, boots).run(request).toList()

        assertThat(pipeline.calls.map { it.first.fromMs to it.first.toMs })
            .containsExactly(1_000L to 5_000L, 5_000L to 9_000L).inOrder()
        assertThat(pipeline.calls.map { it.second.single().id }.toSet()).containsExactly("downgrade_watch")
        val done = steps.last() as ReplayProgress.Done
        assertThat(done.results.single().version).isEqualTo(bundled)
        assertThat(steps.filterIsInstance<ReplayProgress.Running>().last().fraction).isEqualTo(1f)
    }

    @Test
    fun theEndOfTheRangeIsCutToNow() = runTest {
        val pipeline = RecordingPipeline()
        val request = ReplayRequest(ReplaySource.RecorderRange(1_000L, 99_000L), listOf(bundled))

        runner(pipeline, now = 4_000L).run(request).toList()

        assertThat(pipeline.calls.single().first.toMs).isEqualTo(4_000L)
    }

    @Test
    fun aVersionThatDoesNotLoadFailsTheRunWithoutFindings() = runTest {
        val request = ReplayRequest(ReplaySource.RecorderRange(1_000L, 9_000L), listOf(bundled))

        val last = runner(RecordingPipeline(loads = false)).run(request).toList().last()

        assertThat(last).isInstanceOf(ReplayProgress.Failed::class.java)
        assertThat((last as ReplayProgress.Failed).reason).contains("did not load")
    }

    @Test
    fun aFileRunFailsAsADecodeFailureWhenTheAppHasNoOfflineDecode() = runTest {
        val capture = ImportedCapture("id", "a.qmdl", CaptureFormat.QMDL, 10L, "00", 0L)
        val runner = runner(RecordingPipeline())

        val last = runner.run(ReplayRequest(ReplaySource.File(capture), listOf(bundled))).toList().last()

        assertThat(runner.canDecodeFiles.first()).isFalse()
        assertThat((last as ReplayProgress.Failed).decodeError).isTrue()
    }

    private fun fileRunner(files: CaptureFileReplay) = RecorderResearchReplayRunner(
        pipeline = RecordingPipeline(),
        boots = { emptyList() },
        titleOf = { it.reason },
        nowMs = { 10_000L },
        files = files,
    )

    @Test
    fun aFileRunUsesTheOfflineDecodeAndEndsDone() = runTest {
        val capture = ImportedCapture("id", "a.qmdl", CaptureFormat.QMDL, 10L, "00", 0L)
        val runner = fileRunner { _, pins ->
            pins.map { ReplaySegmentResult(emptyList(), emptyList(), listOf(ReplayAnalyzerRun(it.id, 3, "installed", 0)), 1, 1, 0, problems = emptyList()) }
        }

        val last = runner.run(ReplayRequest(ReplaySource.File(capture), listOf(bundled))).toList().last()

        assertThat(runner.canDecodeFiles.first()).isTrue()
        assertThat(last).isInstanceOf(ReplayProgress.Done::class.java)
    }

    @Test
    fun aFileRunThatTheBridgeCannotDecodeFailsAsADecodeFailure() = runTest {
        val capture = ImportedCapture("id", "a.qmdl", CaptureFormat.QMDL, 10L, "00", 0L)
        val runner = fileRunner { _, _ -> throw CaptureDecodeException("decode_timeout") }

        val last = runner.run(ReplayRequest(ReplaySource.File(capture), listOf(bundled))).toList().last()

        assertThat((last as ReplayProgress.Failed).decodeError).isTrue()
        assertThat(last.reason).isEqualTo("decode_timeout")
    }

    @Test
    fun aPacketCaptureFileFailsAsAFormatProblem() = runTest {
        val capture = ImportedCapture("id", "a.pcap", CaptureFormat.PCAP, 10L, "00", 0L)
        val runner = fileRunner { _, _ -> error("must not run") }

        val last = runner.run(ReplayRequest(ReplaySource.File(capture), listOf(bundled))).toList().last()

        assertThat((last as ReplayProgress.Failed).reason).isEqualTo("format_not_supported")
    }

    @Test
    fun onlyBundledVersionsArePinned() {
        assertThat(RecorderResearchReplayRunner.pinOf(bundled)).isEqualTo(ReplayAnalyzer("downgrade_watch", null))
        assertThat(RecorderResearchReplayRunner.pinOf(bundled.copy(origin = VersionOrigin.PREVIOUS))).isNull()
        assertThat(RecorderResearchReplayRunner.pinOf(bundled.copy(analyzerId = "Not-An-Id"))).isNull()
    }

    @Test
    fun incidentVerdictsMapToResearchVerdicts() {
        assertThat(RecorderResearchReplayRunner.verdictOf(Verdict.LIKELY_ATTACK)).isEqualTo(ReplayVerdict.LIKELY)
        assertThat(RecorderResearchReplayRunner.verdictOf(Verdict.WORTH_A_LOOK)).isEqualTo(ReplayVerdict.WORTH_A_LOOK)
        assertThat(RecorderResearchReplayRunner.verdictOf(null)).isEqualTo(ReplayVerdict.INFO)
    }
}
