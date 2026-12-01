package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayCheckpoint
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.research.replay.data.AnalyzerCatalog
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplayProgress
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplayRunner
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * The analyzer versions that the research replay can run: the bundled descriptors, with their
 * title in the app language.
 *
 * Only the installed (bundled) version of each analyzer is listed. The app keeps no archive of
 * earlier descriptor versions and no installed plugin analyzers that the replay engine can load,
 * so it never lists a version that a replay could not run.
 */
class BundledAnalyzerCatalog(
    private val descriptors: BundledDescriptors,
    private val strings: StringLookup,
    private val io: CoroutineDispatcher,
) : AnalyzerCatalog {
    override suspend fun versions(): List<AnalyzerVersion> = withContext(io) {
        descriptors.all().map { descriptor ->
            AnalyzerVersion(
                analyzerId = descriptor.id,
                title = strings.text(descriptor.strings.title.key)?.takeIf { it.isNotBlank() } ?: descriptor.id,
                version = descriptor.version.toString(),
                origin = VersionOrigin.BUNDLED,
            )
        }
    }
}

/**
 * The research replay runner over the recorder's isolated replay pipeline.
 *
 * A recorder range is cut into one segment per boot, like the recorder's own replay runner, and
 * each chosen analyzer version runs alone over every segment. The pipeline is isolated: it never
 * posts a notification, never writes a live incident, never changes the Status verdict and never
 * feeds the policy engine. The research run is not saved; its findings live only in the screen
 * session.
 *
 * - The end of the range is cut to now, so events that arrive during the run do not change it.
 * - A version that the pipeline does not load (for example a version that the app does not ship)
 *   fails the run with the loader's reason. No partial findings are kept.
 * - Imported capture files need the bridge to decode them offline ([files]). Without it,
 *   [canDecodeFiles] is false and a file run fails as a decode failure. Only QMDL files decode: a
 *   PCAP file holds packets, not modem log frames, and fails as a decode failure.
 *
 * @param boots the recorded boots of a range, for the segment limits.
 * @param titleOf the display title of a finding.
 * @param files the offline decode and replay of a capture file, or null when the app has none.
 */
class RecorderResearchReplayRunner(
    private val pipeline: ReplayPipeline,
    private val boots: suspend (ReplayRange) -> List<RecordedBoot>,
    private val titleOf: (Finding) -> String,
    private val nowMs: () -> Long,
    private val files: CaptureFileReplay? = null,
) : ReplayRunner {

    override val canDecodeFiles: Flow<Boolean> = flowOf(files != null)

    override fun run(request: ReplayRequest): Flow<ReplayProgress> = flow {
        val source = request.source
        if (source is ReplaySource.File) {
            runFile(source, request)
            return@flow
        }
        if (source !is ReplaySource.RecorderRange) {
            emit(ReplayProgress.Failed(REASON_NO_OFFLINE_DECODE, decodeError = true))
            return@flow
        }
        val pins = request.versions.map { version ->
            val pin = pinOf(version)
            if (pin == null) {
                emit(ReplayProgress.Failed("$REASON_NOT_RUNNABLE ${version.key}", decodeError = false))
                return@flow
            }
            version to pin
        }
        val to = minOf(source.toMs, nowMs()).coerceAtLeast(0L)
        val range = ReplayRange(minOf(source.fromMs, to), to, source.sims)
        val segments = segmentsOf(range, boots(range))
        val total = (pins.size * segments.size).coerceAtLeast(1)
        var done = 0
        emit(ReplayProgress.Running(0f))
        val results = ArrayList<VersionResult>(pins.size)
        for ((version, pin) in pins) {
            val findings = ArrayList<ReplayFinding>()
            for (segment in segments) {
                if (segment.fromMs >= segment.toMs) {
                    // An empty range holds no event.
                    done++
                    continue
                }
                val result = pipeline.replay(segment, listOf(pin))
                if (result.analyzers.none { it.id == pin.id }) {
                    val why = result.problems.firstOrNull() ?: REASON_NOT_LOADED
                    emit(ReplayProgress.Failed("${version.key}: $why", decodeError = false))
                    return@flow
                }
                findings += findingsOf(result)
                done++
                emit(ReplayProgress.Running(done.toFloat() / total))
            }
            results += VersionResult(version, findings.sortedBy { it.atMs }.take(MAX_FINDINGS_PER_VERSION))
        }
        emit(ReplayProgress.Done(results))
    }.catchFailures()

    /** Runs an imported capture file: the bridge decodes it once and each version runs alone over the events. */
    private suspend fun FlowCollector<ReplayProgress>.runFile(source: ReplaySource.File, request: ReplayRequest) {
        val replay = files
        if (replay == null) {
            emit(ReplayProgress.Failed(REASON_NO_OFFLINE_DECODE, decodeError = true))
            return
        }
        if (source.capture.format != CaptureFormat.QMDL) {
            emit(ReplayProgress.Failed(REASON_FORMAT, decodeError = true))
            return
        }
        val pins = request.versions.map { version ->
            val pin = pinOf(version)
            if (pin == null) {
                emit(ReplayProgress.Failed("$REASON_NOT_RUNNABLE ${version.key}", decodeError = false))
                return
            }
            version to pin
        }
        emit(ReplayProgress.Running(0f))
        val segments = try {
            replay.replay(source.capture, pins.map { it.second })
        } catch (e: CaptureDecodeException) {
            emit(ReplayProgress.Failed(e.reason, decodeError = true))
            return
        }
        val results = ArrayList<VersionResult>(pins.size)
        for ((index, pair) in pins.withIndex()) {
            val (version, pin) = pair
            val result = segments.getOrNull(index)
            if (result == null || result.analyzers.none { it.id == pin.id }) {
                val why = result?.problems?.firstOrNull() ?: REASON_NOT_LOADED
                emit(ReplayProgress.Failed("${version.key}: $why", decodeError = false))
                return
            }
            results += VersionResult(version, findingsOf(result).sortedBy { it.atMs }.take(MAX_FINDINGS_PER_VERSION))
        }
        emit(ReplayProgress.Done(results))
    }

    /** Turns an unexpected failure of the run into [ReplayProgress.Failed]. Cancellation goes up unchanged. */
    private fun Flow<ReplayProgress>.catchFailures(): Flow<ReplayProgress> = catch { error ->
        if (error is CancellationException) throw error
        emit(ReplayProgress.Failed(error.javaClass.simpleName.ifBlank { REASON_FAILED }, decodeError = false))
    }

    /** The findings of one segment, each with the verdict of the strongest incident it joined. */
    private fun findingsOf(result: ReplaySegmentResult): List<ReplayFinding> {
        val verdicts = HashMap<Finding, Verdict>()
        for (incident in result.incidents) {
            for (finding in incident.signals) {
                val old = verdicts[finding]
                if (old == null || incident.verdict.code > old.code) verdicts[finding] = incident.verdict
            }
        }
        return result.findings.map { finding ->
            ReplayFinding(
                key = "${finding.analyzerId}/${finding.reason}/${finding.sim.index}/${finding.tsEpochMs}",
                atMs = finding.tsEpochMs,
                title = titleOf(finding),
                verdict = verdictOf(verdicts[finding]),
                evidence = finding.evidenceSeqs.take(MAX_EVIDENCE).map { "#$it" },
            )
        }
    }

    companion object {
        /** The most findings kept for one analyzer version. */
        const val MAX_FINDINGS_PER_VERSION: Int = 2_000

        /** The most evidence references kept for one finding. */
        const val MAX_EVIDENCE: Int = 32

        const val REASON_NO_OFFLINE_DECODE: String = "offline_decode_not_in_bridge"
        const val REASON_FORMAT: String = "format_not_supported"
        const val REASON_NOT_RUNNABLE: String = "version_not_runnable"
        const val REASON_NOT_LOADED: String = "analyzer_not_loaded"
        const val REASON_FAILED: String = "replay_failed"

        /**
         * The pipeline pin of [version]. A bundled version runs the installed descriptor. Other
         * origins and IDs that are not analyzer IDs give null.
         */
        fun pinOf(version: AnalyzerVersion): ReplayAnalyzer? {
            if (version.origin != VersionOrigin.BUNDLED) return null
            return try {
                ReplayAnalyzer(version.analyzerId, null)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** One segment per recorded boot, with the SIM selection of [range]; empty segments left out. */
        fun segmentsOf(range: ReplayRange, boots: List<RecordedBoot>): List<ReplayRange> {
            val segments = ReplayCheckpoint.plan(range, boots).zipWithNext()
                .filter { (from, to) -> from < to }
                .map { (from, to) -> ReplayRange(from, to, range.sims) }
            return segments.ifEmpty { listOf(range) }
        }

        /** The research verdict of an incident verdict. A finding outside every incident is Info. */
        fun verdictOf(verdict: Verdict?): ReplayVerdict = when (verdict) {
            Verdict.LIKELY_ATTACK -> ReplayVerdict.LIKELY
            Verdict.WORTH_A_LOOK -> ReplayVerdict.WORTH_A_LOOK
            Verdict.INFO, null -> ReplayVerdict.INFO
        }

        /** The title of [finding]: the reason title, else the analyzer title, else the reason key. */
        fun findingTitle(finding: Finding, descriptors: BundledDescriptors, strings: StringLookup): String {
            val descriptor: AnalyzerDescriptor? = descriptors.find(finding.analyzerId, finding.analyzerVersion)
            val key = descriptor?.signalFor(finding.reason)?.strings?.title?.key ?: descriptor?.strings?.title?.key
            return key?.let(strings::text)?.takeIf { it.isNotBlank() } ?: finding.reason
        }
    }
}
