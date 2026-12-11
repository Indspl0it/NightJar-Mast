package dev.nightjar.mast.threading

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.writer.BatchCommitter
import dev.nightjar.mast.store.writer.StoreBatchingWriter
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/**
 * Store batching at the reference rate, on a virtual clock: events pass the production event bus,
 * a subscriber queues each one as an event row in the production batching writer, and a tracing
 * committer records every commit. Each batch must commit at most 1 s after its first row was
 * queued.
 *
 * The app has no production subscriber yet that writes bus events to the store, so this test
 * subscribes itself and builds the rows with the column mapping of the events table.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreBatchLatencyTest {

    /** A committer that records each batch with the virtual time of its commit. */
    private class TracingCommitter(private val nowMs: () -> Long, private val costMs: Long) : BatchCommitter {
        val commits = ArrayList<Pair<Long, List<QueuedRow>>>()

        override suspend fun commit(batch: List<QueuedRow>) {
            // A real transaction takes time. The commit counts as done when it returns.
            if (costMs > 0) delay(costMs)
            commits += nowMs() to batch.toList()
        }
    }

    private class Rig(
        val committer: TracingCommitter,
        val writer: StoreBatchingWriter,
        /** Virtual time at which each row was queued, by event sequence and SIM. */
        val queuedAtMs: HashMap<Pair<Int, Long>, Long>,
    )

    /** The bus, the writer and the subscriber that joins them. */
    private fun TestScope.rig(commitCostMs: Long): Rig {
        val committer = TracingCommitter({ testScheduler.currentTime }, commitCostMs)
        val writer = StoreBatchingWriter(committer, health = { _, _ -> }, scope = backgroundScope)
        val queuedAtMs = HashMap<Pair<Int, Long>, Long>()
        val bus = virtualBus()
        bus.subscribe(name = "store") { envelope ->
            val event = envelope.event
            queuedAtMs[event.sim to event.seq] = testScheduler.currentTime
            check(writer.offer(QueuedRow.Event(rowOf(event)))) { "The writer dropped an event row." }
        }
        // The producer: [RATE_PER_S] events per second, alternating SIMs, then a burst.
        backgroundScope.launch {
            var seq = 0L
            var t = START_MS
            while (t < START_MS + STEADY_MS) {
                publishAt(bus, t, seq++)
                t += STEADY_STEP_MS
            }
            val burstEnd = t + BURST_MS
            while (t < burstEnd) {
                repeat(BURST_PER_MS) { publishAt(bus, t, seq++) }
                t += 1L
            }
        }
        return Rig(committer, writer, queuedAtMs)
    }

    private suspend fun TestScope.publishAt(
        bus: ReorderingEventBus,
        atMs: Long,
        seq: Long,
    ) {
        val now = testScheduler.currentTime
        if (atMs > now) delay(atMs - now)
        val sim = (seq % SIMS).toInt()
        bus.publish(listOf(cellEvent(sim = sim, tsMs = atMs, seq = seq / SIMS + 1L)))
    }

    private fun TestScope.runAll() {
        advanceTimeBy(START_MS + STEADY_MS + BURST_MS + WINDOW_MS + DRAIN_MS)
        runCurrent()
    }

    @Test
    fun `every batch commits at once at the reference rate and in a burst`() = runTest {
        val rig = rig(commitCostMs = 0L)
        runAll()
        checkCommits(rig, allowedMs = 0L, label = "instant commits")
    }

    @Test
    fun `with a real transaction time a row waits at most one commit in progress more`() = runTest {
        // A row that arrives while a transaction runs can only join the next batch. So the bound
        // is the time of the transaction in progress plus the time of its own transaction.
        val rig = rig(commitCostMs = REAL_COMMIT_MS)
        runAll()
        checkCommits(rig, allowedMs = 2 * REAL_COMMIT_MS, label = "$REAL_COMMIT_MS ms commits")
    }

    private fun checkCommits(rig: Rig, allowedMs: Long, label: String) {
        val commits = rig.committer.commits
        assertWithMessage("commits, $label").that(commits).isNotEmpty()
        assertWithMessage("rows, $label").that(commits.sumOf { it.second.size }).isEqualTo(TOTAL_EVENTS)
        for ((committedAtMs, batch) in commits) {
            assertWithMessage("batch size, $label").that(batch.size).isAtMost(BatchingWriter.MAX_BATCH_ROWS)
            val firstQueuedMs = batch.minOf { row -> rig.queuedAtMs.getValue(keyOf(row)) }
            assertWithMessage("delay of the batch done at $committedAtMs ms, $label")
                .that(committedAtMs - firstQueuedMs).isAtMost(allowedMs)
        }
        assertWithMessage("committed, $label").that(rig.writer.stats.committed).isEqualTo(TOTAL_EVENTS.toLong())
        assertWithMessage("queued, $label").that(rig.writer.queued).isEqualTo(0)
    }

    @Test
    fun `a burst during a transaction makes a larger batch and none above the limit`() = runTest {
        val rig = rig(commitCostMs = REAL_COMMIT_MS)
        runAll()
        val sizes = rig.committer.commits.map { it.second.size }
        assertThat(sizes.max()).isGreaterThan(1)
        assertThat(sizes.max()).isAtMost(BatchingWriter.MAX_BATCH_ROWS)
    }

    private fun keyOf(row: QueuedRow): Pair<Int, Long> {
        val event = (row as QueuedRow.Event).row
        return checkNotNull(event.simId).toInt() to event.seq
    }

    /** The events-table row of [event]: the column mapping of the store. */
    private fun rowOf(event: NormalizedEvent): EventRow = EventRow(
        bootId = BOOT_ID,
        source = event.source.value,
        seq = event.seq,
        tsElapsedNs = event.ts_elapsed_ns,
        tsMs = event.ts_wall_ms,
        simId = event.sim.toLong(),
        confidence = event.confidence.value,
        backend = event.backend,
        type = CELL_OBSERVED_FIELD,
        schemaVersion = SCHEMA_VERSION,
        payload = Blob.of(checkNotNull(event.cell_observed) { "Only cell events are used here." }.encode()),
    )

    private companion object {
        const val SIMS = 2
        const val START_MS = 10_000L

        /** The reference rate: 1,000 events per second for 10 s. */
        const val RATE_PER_S = 1_000
        const val STEADY_STEP_MS = 1_000L / RATE_PER_S
        const val STEADY_MS = 10_000L

        /** Then 2 s at 5,000 events per second. */
        const val BURST_MS = 2_000L
        const val BURST_PER_MS = 5

        const val TOTAL_EVENTS = (STEADY_MS / STEADY_STEP_MS + BURST_MS * BURST_PER_MS).toInt()

        /** After the last event: the reorder window, one flush interval and some margin. */
        const val DRAIN_MS = 3_000L

        /** The time of one 500-row transaction of the encrypted database, as the test assumes it. */
        const val REAL_COMMIT_MS = 50L

        const val BOOT_ID = "boot-threading-test"

        /** The field number of the cell event body in the normalized event message. */
        const val CELL_OBSERVED_FIELD = 10
        const val SCHEMA_VERSION = 1
    }
}
