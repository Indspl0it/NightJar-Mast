package dev.nightjar.mast.app.wiring.replay

import android.content.res.AssetManager
import dev.nightjar.mast.app.wiring.detection.DetectionFindingSink
import dev.nightjar.mast.app.wiring.sim.SimIdLookup
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzerRun
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayRunRecord
import dev.nightjar.mast.recorder.replay.runner.ReplayRunState
import dev.nightjar.mast.recorder.replay.runner.ReplayRunStore
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.recorder.replay.runner.ReplayWrite
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.RecordedReplaySource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayParts
import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.engine.ReplaySelection
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ReplayRunWrite
import dev.nightjar.mast.store.api.ReplayRunWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * The on-phone replay harness: the replay engine over the recorded event source.
 *
 * Each call loads the shipped descriptors, cards and rules again and makes new Kotlin analyzers,
 * so no state passes from one segment or run to the next. The engine is isolated: it never posts a
 * notification, never writes a live incident, never changes the Status verdict and never feeds the
 * policy engine. An archived analyzer version that the app does not hold is reported as a problem
 * of the segment, not guessed.
 *
 * @param analyzers makes one new instance of each Kotlin analyzer, by descriptor ID.
 * @param dispatcher where the engine runs: a background dispatcher, never the main thread.
 */
class EngineReplayPipeline(
    private val assets: AssetManager,
    private val source: RecordedEventSource,
    private val analyzers: () -> Map<String, Analyzer>,
    private val dispatcher: CoroutineDispatcher,
) : ReplayPipeline {

    override suspend fun replay(range: ReplayRange, analyzers: List<ReplayAnalyzer>): ReplaySegmentResult =
        replaySource(RecordedReplaySource(source, range), range.sims, analyzers)

    /**
     * Replays any event [source], not only the recorder: the research screens use it for the events
     * of an imported capture file. The same isolation applies.
     */
    suspend fun replaySource(
        source: ReplaySource,
        sims: Set<Int>,
        analyzers: List<ReplayAnalyzer>,
    ): ReplaySegmentResult = withContext(dispatcher) {
        val parts = ReplayParts.fromAssets(assets, kotlinAnalyzers = this@EngineReplayPipeline.analyzers)
        val selection = ReplaySelection(
            analyzers = analyzers.map { AnalyzerPin(it.id, it.version) },
            sims = sims,
        )
        val result = ReplayEngine(parts).run(source, selection)
        ReplaySegmentResult(
            findings = result.findings,
            incidents = result.incidents.map { it.incident },
            analyzers = result.analyzers.map { ReplayAnalyzerRun(it.id, it.version, it.source, it.findings.coerceAtLeast(0)) },
            eventsRead = result.stats.eventsRead.coerceAtLeast(0),
            eventsReplayed = result.stats.eventsReplayed.coerceAtLeast(0),
            eventsUndecodable = result.stats.eventsUndecodable.coerceAtLeast(0),
            findingsDropped = result.stats.findingsDropped.coerceAtLeast(0),
            problems = result.problems,
            eventsByType = result.stats.eventsByType,
        )
    }
}

/**
 * The replay run store over the `replay_runs` and `findings` tables.
 *
 * - The source of each run is `recorder`.
 * - A stored state key that the app does not know reads as failed, so an unknown run never runs.
 * - Replay findings go to the findings table with the run ID and no incident. The SIM row is the
 *   row of the slot at the finding time; a lookup that fails or finds no SIM leaves it empty.
 */
class StoreReplayRunStore(
    private val runs: ReplayDao,
    private val writes: ReplayRunWrites,
    private val simIds: SimIdLookup,
) : ReplayRunStore {

    override suspend fun insert(record: ReplayRunRecord): Long = runs.insertRun(rowOf(record.copy(id = 0)))

    override suspend fun get(id: Long): ReplayRunRecord? = runs.run(id)?.let(::recordOf)

    override suspend fun replaceIf(record: ReplayRunRecord, expected: Set<ReplayRunState>): ReplayWrite =
        writeOf(writes.replaceIf(rowOf(record), expected.mapTo(HashSet()) { it.key }))

    override suspend fun commitSegment(
        record: ReplayRunRecord,
        findings: List<Finding>,
        expected: Set<ReplayRunState>,
    ): ReplayWrite {
        val rows = findings.map { finding -> DetectionFindingSink.rowOf(finding, simIdOf(finding)) }
        return writeOf(writes.commitSegment(rowOf(record), rows, expected.mapTo(HashSet()) { it.key }))
    }

    override suspend fun unfinished(): List<ReplayRunRecord> = runs.unfinished().map(::recordOf)

    private suspend fun simIdOf(finding: Finding): Long? {
        if (finding.sim == SimSlot.DEVICE) return null
        return try {
            simIds.simIdForSlot(finding.sim, finding.tsEpochMs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        /** The source key of a replay of the recorder's events. */
        const val SOURCE_RECORDER: String = "recorder"

        fun rowOf(record: ReplayRunRecord): ReplayRunRow = ReplayRunRow(
            id = record.id,
            createdMs = record.createdMs,
            source = SOURCE_RECORDER,
            sourceRef = record.sourceRef,
            analyzers = record.analyzers,
            state = record.state.key,
            checkpoint = record.checkpoint?.let { Blob.of(it.toByteArray()) },
            summary = record.summary,
            finishedMs = record.finishedMs,
        )

        fun recordOf(row: ReplayRunRow): ReplayRunRecord = ReplayRunRecord(
            id = row.id,
            createdMs = row.createdMs,
            sourceRef = row.sourceRef.orEmpty(),
            analyzers = row.analyzers,
            state = stateOf(row.state),
            checkpoint = row.checkpoint?.let { checkpointOf(it) },
            summary = row.summary,
            finishedMs = row.finishedMs,
        )

        private fun checkpointOf(blob: Blob): ByteString = blob.toByteArray().toByteString()

        private fun stateOf(key: String): ReplayRunState = ReplayRunState.fromKey(key) ?: ReplayRunState.FAILED

        private fun writeOf(write: ReplayRunWrite): ReplayWrite = when (write) {
            ReplayRunWrite.Done -> ReplayWrite.Done
            ReplayRunWrite.Missing -> ReplayWrite.Missing
            is ReplayRunWrite.Conflict -> ReplayWrite.Conflict(stateOf(write.state))
        }
    }
}
