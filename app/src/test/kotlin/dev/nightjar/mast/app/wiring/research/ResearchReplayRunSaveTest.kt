package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.correlation.finding
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzer
import dev.nightjar.mast.recorder.replay.runner.ReplayAnalyzerRun
import dev.nightjar.mast.recorder.replay.runner.ReplayPipeline
import dev.nightjar.mast.recorder.replay.runner.ReplayRunRecord
import dev.nightjar.mast.recorder.replay.runner.ReplayRunState
import dev.nightjar.mast.recorder.replay.runner.ReplayRunStore
import dev.nightjar.mast.recorder.replay.runner.ReplaySegmentResult
import dev.nightjar.mast.recorder.replay.runner.ReplayWrite
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.ReplayProgress
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.VersionOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The research replay over recorded events: what the run counts, and the row it saves. */
@OptIn(ExperimentalCoroutinesApi::class)
class ResearchReplayRunSaveTest {

    private val netDetector = AnalyzerVersion("downgrade_watch", "Downgrade watch", "3", VersionOrigin.BUNDLED)
    private val cellDetector = AnalyzerVersion("cell_watch", "Cell watch", "1", VersionOrigin.BUNDLED)

    private class MemoryRunStore : ReplayRunStore {
        val rows = LinkedHashMap<Long, ReplayRunRecord>()
        val findings = LinkedHashMap<Long, List<Finding>>()

        override suspend fun insert(record: ReplayRunRecord): Long {
            val id = rows.size + 1L
            rows[id] = record.copy(id = id)
            return id
        }

        override suspend fun get(id: Long): ReplayRunRecord? = rows[id]

        override suspend fun replaceIf(record: ReplayRunRecord, expected: Set<ReplayRunState>): ReplayWrite {
            val stored = rows[record.id] ?: return ReplayWrite.Missing
            if (stored.state !in expected) return ReplayWrite.Conflict(stored.state)
            rows[record.id] = record
            return ReplayWrite.Done
        }

        override suspend fun commitSegment(
            record: ReplayRunRecord,
            findings: List<Finding>,
            expected: Set<ReplayRunState>,
        ): ReplayWrite {
            val write = replaceIf(record, expected)
            if (write == ReplayWrite.Done) this.findings[record.id] = (this.findings[record.id] ?: emptyList()) + findings
            return write
        }

        override suspend fun unfinished(): List<ReplayRunRecord> = rows.values.filter { !it.state.finished }
    }

    /** A pipeline that reads [byType] events of a boot and makes [findings] for the analyzer it runs. */
    private class RecordedPipeline(
        private val byType: Map<EventType, Long>,
        private val findings: List<Finding> = emptyList(),
        private val undecodable: Long = 0,
    ) : ReplayPipeline {
        override suspend fun replay(range: ReplayRange, analyzers: List<ReplayAnalyzer>): ReplaySegmentResult {
            val replayed = byType.values.sum()
            return ReplaySegmentResult(
                findings = findings.filter { f -> analyzers.any { it.id == f.analyzerId } },
                incidents = emptyList(),
                analyzers = analyzers.map { ReplayAnalyzerRun(it.id, 3, "installed", 0) },
                eventsRead = replayed + undecodable,
                eventsReplayed = replayed,
                eventsUndecodable = undecodable,
                eventsByType = byType,
            )
        }
    }

    private fun runner(
        pipeline: ReplayPipeline,
        store: MemoryRunStore,
        ledger: ReplayLedger? = StoreReplayLedger(store) { 10_000L },
    ) = RecorderResearchReplayRunner(
        pipeline = pipeline,
        boots = { listOf(RecordedBoot("a", 1_000L)) },
        titleOf = { it.reason },
        nowMs = { 10_000L },
        inputTypes = { id ->
            when (id) {
                "downgrade_watch" -> setOf(EventType.NET_TYPE_CHANGED)
                else -> setOf(EventType.CELL_OBSERVED)
            }
        },
        ledger = ledger,
    )

    private fun request(vararg versions: AnalyzerVersion) =
        ReplayRequest(ReplaySource.RecorderRange(1_000L, 9_000L), versions.toList())

    @Test
    fun aRunOverRecordedEventsIsSavedWithCountsAndFindings() = runTest {
        val store = MemoryRunStore()
        val pipeline = RecordedPipeline(
            byType = mapOf(EventType.NET_TYPE_CHANGED to 5L, EventType.CELL_OBSERVED to 3L),
            findings = listOf(finding("downgrade_watch", "to_2g", minute = 1)),
        )

        val done = runner(pipeline, store).run(request(netDetector)).toList().last() as ReplayProgress.Done

        assertThat(done.totals.eventsRead).isEqualTo(8L)
        assertThat(done.totals.eventsReplayed).isEqualTo(8L)
        assertThat(done.totals.runId).isEqualTo(1L)
        assertThat(done.totals.saveFailed).isFalse()
        assertThat(done.results.single().inputEvents).isEqualTo(5L)
        assertThat(done.results.single().findings).hasSize(1)
        val row = store.rows.getValue(1L)
        assertThat(row.state).isEqualTo(ReplayRunState.COMPLETE)
        assertThat(row.finishedMs).isEqualTo(10_000L)
        assertThat(row.summary).contains("\"events_replayed\":8")
        assertThat(store.findings.getValue(1L)).hasSize(1)
        assertThat(store.unfinished()).isEmpty()
    }

    @Test
    fun aDetectorWithoutInputOfItsTypeReportsZeroInputEvents() = runTest {
        val store = MemoryRunStore()
        val pipeline = RecordedPipeline(byType = mapOf(EventType.CELL_OBSERVED to 4L))

        val done = runner(pipeline, store).run(request(netDetector, cellDetector)).toList().last() as ReplayProgress.Done

        val byId = done.results.associateBy { it.version.analyzerId }
        assertThat(byId.getValue("downgrade_watch").inputEvents).isEqualTo(0L)
        assertThat(byId.getValue("cell_watch").inputEvents).isEqualTo(4L)
        // Both detectors read the same events: the run counts them once.
        assertThat(done.totals.eventsReplayed).isEqualTo(4L)
    }

    @Test
    fun aRangeWithoutRecordedEventsIsSavedAsAnEmptyRun() = runTest {
        val store = MemoryRunStore()

        val done = runner(RecordedPipeline(emptyMap()), store).run(request(netDetector)).toList().last() as ReplayProgress.Done

        assertThat(done.totals.eventsRead).isEqualTo(0L)
        assertThat(done.results.single().inputEvents).isEqualTo(0L)
        assertThat(store.rows.getValue(1L).state).isEqualTo(ReplayRunState.COMPLETE)
    }

    @Test
    fun undecodableRecordsAreCounted() = runTest {
        val store = MemoryRunStore()
        val pipeline = RecordedPipeline(emptyMap(), undecodable = 7L)

        val done = runner(pipeline, store).run(request(netDetector)).toList().last() as ReplayProgress.Done

        assertThat(done.totals.eventsUndecodable).isEqualTo(7L)
        assertThat(done.totals.eventsReplayed).isEqualTo(0L)
    }

    @Test
    fun aFailedSaveDoesNotFailTheRun() = runTest {
        val store = MemoryRunStore()
        val ledger = ReplayLedger { error("disk full") }
        val pipeline = RecordedPipeline(mapOf(EventType.NET_TYPE_CHANGED to 2L))

        val done = runner(pipeline, store, ledger).run(request(netDetector)).toList().last() as ReplayProgress.Done

        assertThat(done.totals.saveFailed).isTrue()
        assertThat(done.totals.runId).isNull()
        assertThat(done.results.single().inputEvents).isEqualTo(2L)
    }

    @Test
    fun aDetectorThatDoesNotLoadSavesAFailedRunWithoutFindings() = runTest {
        val store = MemoryRunStore()
        val pipeline = ReplayPipeline { _, _ ->
            ReplaySegmentResult(emptyList(), emptyList(), emptyList(), 1, 1, 0, problems = listOf("did not load"))
        }

        val last = runner(pipeline, store).run(request(netDetector)).toList().last()

        assertThat(last).isInstanceOf(ReplayProgress.Failed::class.java)
        val row = store.rows.getValue(1L)
        assertThat(row.state).isEqualTo(ReplayRunState.FAILED)
        assertThat(store.findings).isEmpty()
    }

    @Test
    fun aCancelledRunIsSavedAsCancelled() = runTest(UnconfinedTestDispatcher()) {
        val store = MemoryRunStore()
        val gate = CompletableDeferred<Unit>()
        val pipeline = ReplayPipeline { _, _ ->
            gate.await()
            error("not reached")
        }

        val job = launch { runner(pipeline, store).run(request(netDetector)).toList() }
        job.cancel()
        job.join()

        assertThat(store.rows.getValue(1L).state).isEqualTo(ReplayRunState.CANCELLED)
    }
}
