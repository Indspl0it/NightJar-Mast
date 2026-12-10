package dev.nightjar.mast.app.wiring.research

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayCheckpoint
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayRunRecord
import dev.nightjar.mast.recorder.replay.runner.ReplayRunState
import dev.nightjar.mast.recorder.replay.runner.ReplayRunStore
import dev.nightjar.mast.recorder.replay.runner.ReplayWrite
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.recorder.replay.runner.ReplaySummary
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.research.replay.data.AnalyzerCatalog
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplayProgress
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplayRunner
import dev.nightjar.mast.research.replay.data.ReplayTotals
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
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
 * feeds the policy engine. A finished recorder run is saved to the `replay_runs` table with its
 * findings, in one step at the end of the run, so no unfinished row stays behind when the app
 * stops. A run that fails or is cancelled is saved too, with its state and no findings. A failed
 * save never fails the run: the result shows that the run is not in the history.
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
 * @param inputTypes the event types that the analyzer with an ID reads. An empty set means the
 *   analyzer is not known to read one type, so its input count is every replayed event.
 * @param ledger where finished recorder runs are saved, or null to save nothing.
 */
class RecorderResearchReplayRunner(
    private val pipeline: ReplayPipeline,
    private val boots: suspend (ReplayRange) -> List<RecordedBoot>,
    private val titleOf: (Finding) -> String,
    private val nowMs: () -> Long,
    private val files: CaptureFileReplay? = null,
    private val inputTypes: (String) -> Set<EventType> = { emptySet() },
    private val ledger: ReplayLedger? = null,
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
        val run = RecorderRun(range, pins.map { it.second })
        try {
            val segments = segmentsOf(range, boots(range))
            run.segmentsTotal = segments.size
            val total = (pins.size * segments.size).coerceAtLeast(1)
            var done = 0
            emit(ReplayProgress.Running(0f))
            val results = ArrayList<VersionResult>(pins.size)
            for ((index, pair) in pins.withIndex()) {
                val (version, pin) = pair
                val findings = ArrayList<ReplayFinding>()
                val needed = inputTypes(pin.id)
                var input = 0L
                var replayed = 0L
                for (segment in segments) {
                    if (segment.fromMs >= segment.toMs) {
                        // An empty range holds no event.
                        done++
                        continue
                    }
                    val result = pipeline.replay(segment, listOf(pin))
                    if (result.analyzers.none { it.id == pin.id }) {
                        val why = result.problems.firstOrNull() ?: REASON_NOT_LOADED
                        val reason = "${version.key}: $why"
                        run.save(ReplayRunState.FAILED, reason, keepFindings = false)
                        emit(ReplayProgress.Failed(reason, decodeError = false))
                        return@flow
                    }
                    findings += findingsOf(result)
                    run.add(pin, result, first = index == 0)
                    replayed += result.eventsReplayed
                    input += needed.sumOf { type -> result.eventsByType[type] ?: 0L }
                    done++
                    emit(ReplayProgress.Running(done.toFloat() / total))
                }
                val kept = findings.sortedBy { it.atMs }.take(MAX_FINDINGS_PER_VERSION)
                results += VersionResult(version, kept, inputEvents = if (needed.isEmpty()) replayed else input)
            }
            val saved = run.save(ReplayRunState.COMPLETE, null, keepFindings = true)
            emit(ReplayProgress.Done(results, run.totals(saved)))
        } catch (error: CancellationException) {
            withContext(NonCancellable) { run.save(ReplayRunState.CANCELLED, null, keepFindings = false) }
            throw error
        } catch (error: Exception) {
            withContext(NonCancellable) {
                run.save(ReplayRunState.FAILED, error.javaClass.simpleName.ifBlank { REASON_FAILED }, keepFindings = false)
            }
            throw error
        }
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
            val needed = inputTypes(pin.id)
            val input = if (needed.isEmpty()) result.eventsReplayed else needed.sumOf { type -> result.eventsByType[type] ?: 0L }
            results += VersionResult(
                version,
                findingsOf(result).sortedBy { it.atMs }.take(MAX_FINDINGS_PER_VERSION),
                inputEvents = input,
            )
        }
        val first = segments.firstOrNull()
        val totals = ReplayTotals(
            eventsRead = first?.eventsRead ?: 0L,
            eventsReplayed = first?.eventsReplayed ?: 0L,
            eventsUndecodable = first?.eventsUndecodable ?: 0L,
            segments = 1,
        )
        emit(ReplayProgress.Done(results, totals))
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

    /** What a recorder run collects for the saved row: the counts of the first pass and every finding. */
    private inner class RecorderRun(private val range: ReplayRange, private val pins: List<ReplayAnalyzer>) {
        var segmentsTotal: Int = 0
        private var summary = ReplaySummary()
        private var eventsRead = 0L
        private var eventsReplayed = 0L
        private var eventsUndecodable = 0L
        private var saveFailed = false
        // By pin, not by analyzer ID: two versions of one analyzer each keep their own findings and limit.
        private val findings = LinkedHashMap<ReplayAnalyzer, ArrayList<Finding>>()

        /** Adds one segment of one analyzer. Every analyzer reads the same events, so only the [first] pass counts them. */
        fun add(pin: ReplayAnalyzer, result: ReplaySegmentResult, first: Boolean) {
            summary = summary.plus(result)
            if (first) {
                eventsRead += result.eventsRead
                eventsReplayed += result.eventsReplayed
                eventsUndecodable += result.eventsUndecodable
            }
            findings.getOrPut(pin) { ArrayList() } += result.findings
        }

        /** Saves the run and returns its row ID, or null when nothing is saved or the save failed. */
        suspend fun save(state: ReplayRunState, error: String?, keepFindings: Boolean): Long? {
            val target = ledger ?: return null
            val stored = if (keepFindings) {
                findings.values.flatMap { list -> list.sortedBy { it.tsEpochMs }.take(MAX_FINDINGS_PER_VERSION) }
            } else {
                emptyList()
            }
            val counted = summary.copy(
                segmentsDone = segmentsTotal,
                eventsRead = eventsRead,
                eventsReplayed = eventsReplayed,
                eventsUndecodable = eventsUndecodable,
            )
            return try {
                target.save(SavedReplay(range, pins, state, counted, segmentsTotal, error, stored))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NjLog.w(TAG, "Replay run not saved: ${e.javaClass.simpleName}.")
                saveFailed = true
                null
            }
        }

        fun totals(runId: Long?): ReplayTotals = ReplayTotals(
            eventsRead = eventsRead,
            eventsReplayed = eventsReplayed,
            eventsUndecodable = eventsUndecodable,
            segments = segmentsTotal,
            fromMs = range.fromMs,
            toMs = range.toMs,
            runId = runId,
            saveFailed = saveFailed,
        )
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

/** A finished research run for the `replay_runs` table. */
data class SavedReplay(
    val range: ReplayRange,
    val pins: List<ReplayAnalyzer>,
    val state: ReplayRunState,
    val summary: ReplaySummary,
    val segmentsTotal: Int,
    val error: String?,
    val findings: List<Finding>,
)

/** Saves finished research runs. */
fun interface ReplayLedger {
    /** Saves [run] and returns its row ID. Throws when the store refuses it. */
    suspend fun save(run: SavedReplay): Long
}

/**
 * The research run ledger over the replay run store: one row in a finished state, then its findings
 * with the run ID. No unfinished row exists, so the recorder's own replay worker never resumes it.
 */
class StoreReplayLedger(
    private val store: ReplayRunStore,
    private val nowMs: () -> Long,
) : ReplayLedger {
    override suspend fun save(run: SavedReplay): Long {
        val now = nowMs().coerceAtLeast(0L)
        val record = ReplayRunRecord(
            createdMs = now,
            sourceRef = sourceRef(run.range),
            analyzers = ReplaySummary.analyzersJson(run.pins),
            state = run.state,
            checkpoint = null,
            summary = run.summary.toJson(run.segmentsTotal, run.error),
            finishedMs = now,
        )
        val id = store.insert(record)
        check(id > 0) { "The store gave no row ID for the replay run." }
        if (run.findings.isNotEmpty()) {
            val write = store.commitSegment(record.copy(id = id), run.findings, setOf(run.state))
            check(write == ReplayWrite.Done) { "The replay findings were not saved: $write" }
        }
        return id
    }

    companion object {
        /** The range as plain text: `from-to` in wall-clock milliseconds, then the SIM slots. Same format as the recorder's runner. */
        fun sourceRef(range: ReplayRange): String {
            val sims = if (range.sims.isEmpty()) "all" else range.sims.sorted().joinToString(",")
            return "${range.fromMs}-${range.toMs};sims=$sims"
        }
    }
}

private const val TAG = "ResearchReplay"
