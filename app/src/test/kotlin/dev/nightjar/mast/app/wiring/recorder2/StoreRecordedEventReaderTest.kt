package dev.nightjar.mast.app.wiring.recorder2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.events.RecordedEvent
import dev.nightjar.mast.recorder.replay.source.EventPosition
import dev.nightjar.mast.recorder.replay.source.RecordedBoot
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.RecordedGap
import dev.nightjar.mast.recorder.replay.source.ReplayItem
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StoreRecordedEventReaderTest {

    /** An in-memory store: rows by wall time then id, as the DAO contract says. */
    private class FakeRows : EventRowSource {
        val rows = ArrayList<EventRow>()
        val slots = HashMap<Long, Int>()
        val gapRows = ArrayList<MonitoringGapRow>()
        var betweenCalls = 0
        var slotCalls = 0

        override suspend fun between(fromMs: Long, toMs: Long, limit: Int): List<EventRow> {
            betweenCalls++
            return rows.filter { it.tsMs >= fromMs && it.tsMs < toMs }
                .sortedWith(compareBy<EventRow> { it.tsMs }.thenBy { it.id })
                .take(limit)
        }

        override suspend fun byIds(ids: Collection<Long>): List<EventRow> {
            val wanted = ids.toSet()
            return rows.filter { it.id in wanted }.sortedWith(compareBy<EventRow> { it.tsMs }.thenBy { it.id })
        }

        override suspend fun slotOf(simId: Long): Int? {
            slotCalls++
            return slots[simId]
        }

        override suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow> =
            gapRows.filter { it.startMs < toMs && (it.endMs ?: Long.MAX_VALUE) >= fromMs }
    }

    private var nextId = 1L

    private fun row(
        tsMs: Long,
        elapsedNs: Long,
        seq: Long = elapsedNs,
        bootId: String = "boot-a",
        simId: Long? = null,
        source: Int = 1,
    ): EventRow = EventRow(
        id = nextId++,
        bootId = bootId,
        source = source,
        seq = seq,
        tsElapsedNs = elapsedNs,
        tsMs = tsMs,
        simId = simId,
        confidence = 2,
        backend = "test",
        type = 12,
        schemaVersion = 0,
        payload = Blob.of(byteArrayOf(seq.toByte())),
        rawRefs = null,
        cellKey = null,
    )

    private fun reader(rows: FakeRows, chunk: Int = 3, cap: Int = 1_000) = StoreRecordedEventReader(rows, chunk, cap)

    private suspend fun allPages(
        reader: StoreRecordedEventReader,
        bootId: String,
        fromMs: Long,
        toMs: Long,
        sims: Set<Int> = emptySet(),
        limit: Int = 2,
    ): List<RecordedEvent> {
        val out = ArrayList<RecordedEvent>()
        var after: EventPosition? = null
        while (true) {
            val page = reader.events(bootId, fromMs, toMs, sims, after, limit)
            out += page
            if (page.size < limit) break
            after = EventPosition.of(page.last())
        }
        return out
    }

    @Test
    fun pagesFollowTheEventPositionWhenTheWallClockStepsBack() = runTest {
        val rows = FakeRows()
        // The wall clock stepped back by 50 s between the second and third event.
        rows.rows += row(tsMs = 100_000, elapsedNs = 1)
        rows.rows += row(tsMs = 101_000, elapsedNs = 2)
        rows.rows += row(tsMs = 51_000, elapsedNs = 3)
        rows.rows += row(tsMs = 52_000, elapsedNs = 4)
        rows.rows += row(tsMs = 53_000, elapsedNs = 5)
        val reader = reader(rows)

        val boots = reader.boots(0, 200_000, emptySet())
        val events = allPages(reader, "boot-a", 0, 200_000)

        assertThat(boots).containsExactly(RecordedBoot("boot-a", 51_000))
        assertThat(events.map { it.tsElapsedNs }).containsExactly(1L, 2L, 3L, 4L, 5L).inOrder()
    }

    @Test
    fun manyEventsInOneMillisecondAreEachReadOnce() = runTest {
        val rows = FakeRows()
        repeat(10) { rows.rows += row(tsMs = 5_000, elapsedNs = it.toLong() + 1) }
        rows.rows += row(tsMs = 6_000, elapsedNs = 20)
        val reader = reader(rows, chunk = 2)

        reader.boots(0, 10_000, emptySet())
        val events = allPages(reader, "boot-a", 0, 10_000, limit = 4)

        assertThat(events.map { it.tsElapsedNs }).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 20L).inOrder()
        assertThat(reader.truncatedScans).isEqualTo(0)
    }

    @Test
    fun simFilterKeepsDeviceRowsAndLeavesOutRemovedSims() = runTest {
        val rows = FakeRows()
        rows.slots[7L] = 0
        rows.slots[8L] = 1
        rows.rows += row(tsMs = 1_000, elapsedNs = 1, simId = 7L)
        rows.rows += row(tsMs = 2_000, elapsedNs = 2, simId = 8L)
        rows.rows += row(tsMs = 3_000, elapsedNs = 3, simId = null)
        // SIM row 9 has no slot now: it was removed.
        rows.rows += row(tsMs = 4_000, elapsedNs = 4, simId = 9L)
        val reader = reader(rows)

        reader.boots(0, 10_000, setOf(0))
        val slotZero = allPages(reader, "boot-a", 0, 10_000, sims = setOf(0), limit = 10)
        reader.boots(0, 10_000, emptySet())
        val all = allPages(reader, "boot-a", 0, 10_000, limit = 10)

        assertThat(slotZero.map { it.tsElapsedNs to it.sim }).containsExactly(1L to 0, 3L to -1).inOrder()
        assertThat(all.map { it.tsElapsedNs to it.sim }).containsExactly(1L to 0, 2L to 1, 3L to -1).inOrder()
        assertThat(reader.unplacedRows).isGreaterThan(0)
    }

    @Test
    fun aRangeOverTheIndexCapGivesTheSamePages() = runTest {
        val rows = FakeRows()
        val walls = listOf(9_000L, 1_000L, 5_000L, 5_000L, 2_000L, 8_000L, 3_000L)
        walls.forEachIndexed { i, ms -> rows.rows += row(tsMs = ms, elapsedNs = i.toLong() + 1) }
        rows.rows += row(tsMs = 4_000, elapsedNs = 1, bootId = "boot-b")

        val indexed = reader(rows, chunk = 2, cap = 1_000)
        indexed.boots(0, 10_000, emptySet())
        val scanned = reader(rows, chunk = 2, cap = 3)
        scanned.boots(0, 10_000, emptySet())

        val expected = allPages(indexed, "boot-a", 0, 10_000, limit = 3)
        assertThat(expected.map { it.tsElapsedNs }).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L).inOrder()
        assertThat(allPages(scanned, "boot-a", 0, 10_000, limit = 3)).isEqualTo(expected)
    }

    @Test
    fun aRowRemovedAfterTheIndexIsSkippedAndThePageIsFilled() = runTest {
        val rows = FakeRows()
        repeat(6) { rows.rows += row(tsMs = 1_000L + it, elapsedNs = it.toLong() + 1) }
        val reader = reader(rows)
        reader.boots(0, 10_000, emptySet())
        // Retention removes the second event.
        rows.rows.removeAll { it.tsElapsedNs == 2L }

        val first = reader.events("boot-a", 0, 10_000, emptySet(), null, 3)

        assertThat(first.map { it.tsElapsedNs }).containsExactly(1L, 3L, 4L).inOrder()
    }

    @Test
    fun eventsWithoutBootsBuildTheIndexAndKeepTheBootApart() = runTest {
        val rows = FakeRows()
        rows.rows += row(tsMs = 1_000, elapsedNs = 1, bootId = "boot-a")
        rows.rows += row(tsMs = 2_000, elapsedNs = 1, bootId = "boot-b")
        val reader = reader(rows)

        val page = reader.events("boot-b", 0, 10_000, emptySet(), null, 10)

        assertThat(page.map { it.bootId }).containsExactly("boot-b")
    }

    @Test
    fun rowFieldsAreCopied() = runTest {
        val rows = FakeRows()
        rows.slots[3L] = 1
        rows.rows += row(tsMs = 1_000, elapsedNs = 42, seq = 7, simId = 3L, source = 2)
        val reader = reader(rows)

        val event = reader.events("boot-a", 0, 10_000, emptySet(), null, 10).single()

        assertThat(event.bootId).isEqualTo("boot-a")
        assertThat(event.source).isEqualTo(2)
        assertThat(event.seq).isEqualTo(7)
        assertThat(event.tsElapsedNs).isEqualTo(42)
        assertThat(event.tsMs).isEqualTo(1_000)
        assertThat(event.sim).isEqualTo(1)
        assertThat(event.type).isEqualTo(12)
        assertThat(event.payload.toByteArray().toList()).containsExactly(7.toByte())
        assertThat(event.rawRefs).isNull()
    }

    @Test
    fun emptyOrInvertedRangesAndNoLimitGiveNothing() = runTest {
        val rows = FakeRows()
        rows.rows += row(tsMs = 1_000, elapsedNs = 1)
        val reader = reader(rows)

        assertThat(reader.boots(5_000, 5_000, emptySet())).isEmpty()
        assertThat(reader.boots(6_000, 5_000, emptySet())).isEmpty()
        assertThat(reader.events("boot-a", 0, 10_000, emptySet(), null, 0)).isEmpty()
        assertThat(reader.gaps(6_000, 5_000)).isEmpty()
        assertThat(rows.betweenCalls).isEqualTo(0)
    }

    @Test
    fun gapsGetTheCurrentSlotAndARemovedSimShowsForEverySim() = runTest {
        val rows = FakeRows()
        rows.slots[7L] = 1
        rows.gapRows += MonitoringGapRow(id = 1, startMs = 1_000, endMs = 2_000, cause = "process_death", simId = 7L)
        rows.gapRows += MonitoringGapRow(id = 2, startMs = 3_000, endMs = null, cause = "modem_restart", simId = 9L)
        rows.gapRows += MonitoringGapRow(id = 3, startMs = 4_000, endMs = 4_500, cause = "process_death", simId = null)
        val reader = reader(rows)

        val gaps = reader.gaps(0, 10_000)

        assertThat(gaps).containsExactly(
            RecordedGap(1_000, 2_000, "process_death", 1),
            RecordedGap(3_000, null, "modem_restart", null),
            RecordedGap(4_000, 4_500, "process_death", null),
        ).inOrder()
    }

    @Test
    fun theSimSlotIsLookedUpOncePerQuery() = runTest {
        val rows = FakeRows()
        rows.slots[7L] = 0
        repeat(5) { rows.rows += row(tsMs = 1_000L + it, elapsedNs = it.toLong() + 1, simId = 7L) }
        val reader = reader(rows)

        reader.boots(0, 10_000, emptySet())
        allPages(reader, "boot-a", 0, 10_000, limit = 2)

        assertThat(rows.slotCalls).isEqualTo(1)
    }

    @Test
    fun theReplaySourceReadsEveryBootInOrderWithItsGaps() = runTest {
        val rows = FakeRows()
        rows.rows += row(tsMs = 1_000, elapsedNs = 1, bootId = "boot-a")
        rows.rows += row(tsMs = 2_000, elapsedNs = 2, bootId = "boot-a")
        rows.rows += row(tsMs = 5_000, elapsedNs = 1, bootId = "boot-b")
        rows.gapRows += MonitoringGapRow(id = 1, startMs = 3_000, endMs = 4_000, cause = "process_death")
        val source = RecordedEventSource(reader(rows))

        val items = source.replay(ReplayRange(0, 10_000)).toList()

        val shape = items.map { item ->
            when (item) {
                is ReplayItem.Event -> "${item.row.bootId}:${item.row.tsMs}"
                is ReplayItem.Gap -> "gap:${item.gap.startMs}"
            }
        }
        assertThat(shape).containsExactly("boot-a:1000", "boot-a:2000", "gap:3000", "boot-b:5000").inOrder()
    }
}
