package dev.nightjar.mast.app.wiring.fakebs

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeEventDao
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class StoredFakeBsEventSourceTest {
    private val now = 1_800_000_000_000L
    private var clock = now
    private var seq = 0L

    // Synthetic test network 001-01. No real identifiers.
    private val body = FakeBsBlocked(
        net_type = NetType.NET_TYPE_GSM,
        arfcn = 62,
        cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 50_117L),
    )

    private fun row(tsMs: Long, type: Int = StoredFakeBsEventSource.FAKE_BS_BLOCKED_FIELD, simId: Long? = null) = EventRow(
        bootId = "boot",
        source = 1,
        seq = seq++,
        tsElapsedNs = 0,
        tsMs = tsMs,
        simId = simId,
        confidence = 1,
        backend = "oplus",
        type = type,
        schemaVersion = 1,
        payload = Blob.of(FakeBsBlocked.ADAPTER.encode(body)),
    )

    private fun source(dao: EventDao) = StoredFakeBsEventSource(dao, Dispatchers.Unconfined) { clock }

    @Test
    fun theFieldNumberIsTheFakeBsBlockedBodyOfTheContract() {
        // Tag of field 26, wire type 2 (length delimited), then an empty body.
        val tag = (StoredFakeBsEventSource.FAKE_BS_BLOCKED_FIELD shl 3) or 2
        val bytes = byteArrayOf((tag and 0x7F or 0x80).toByte(), (tag shr 7).toByte(), 0)

        val event = NormalizedEvent.ADAPTER.decode(bytes)

        assertThat(EventType.of(event)).isEqualTo(EventType.FAKE_BS_BLOCKED)
    }

    @Test
    fun onlyFakeBsEventsComeBackNewestFirst() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - 3_000), row(now - 1_000), row(now - 2_000, type = 1), row(now - 2_000)))

        val events = source(dao).newest(10)

        assertThat(events.map { it.tsMs }).containsExactly(now - 1_000, now - 2_000, now - 3_000).inOrder()
    }

    @Test
    fun theLimitCutsTheListAndAnEmptyStoreGivesAnEmptyList() = runTest {
        val dao = FakeEventDao()
        assertThat(source(dao).newest(5)).isEmpty()
        dao.insertEvents(listOf(row(now - 3_000), row(now - 2_000), row(now - 1_000)))

        assertThat(source(dao).newest(2).map { it.tsMs }).containsExactly(now - 1_000, now - 2_000).inOrder()
        assertThat(source(dao).newest(0)).isEmpty()
    }

    @Test
    fun theSimSlotComesFromTheSimRow() = runTest {
        val dao = FakeEventDao()
        val simId = dao.upsertSim(SimRow(iccidHash = "hash-a", slot = 1, chipColor = "sim2", firstSeenMs = 0, lastSeenMs = 0))
        dao.insertEvents(listOf(row(now - 1_000, simId = simId), row(now - 2_000)))

        val events = source(dao).newest(10)

        assertThat(events.map { it.simSlot }).containsExactly(1, null).inOrder()
    }

    @Test
    fun aLaterReadAddsTheNewEventsOnceAndKeepsTheOldOnes() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - 5_000), row(now - 4_000)))
        val source = source(dao)
        assertThat(source.newest(10)).hasSize(2)

        clock = now + 1_000
        dao.insertEvents(listOf(row(now - 3_000)))
        // A row that was committed late, a little older than the newest one that the source holds.
        dao.insertEvents(listOf(row(now - 4_500)))
        val again = source.newest(10)

        assertThat(again.map { it.tsMs }).containsExactly(now - 3_000, now - 4_000, now - 4_500, now - 5_000).inOrder()
        assertThat(again.map { it.id }.toSet()).hasSize(4)
    }

    @Test
    fun aReportOlderThanTheHistoryIsDropped() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - StoredFakeBsEventSource.HISTORY_MS - 1), row(now - 1_000)))
        val source = source(dao)
        assertThat(source.newest(10).map { it.tsMs }).containsExactly(now - 1_000)

        clock = now + StoredFakeBsEventSource.HISTORY_MS
        assertThat(source.newest(10)).isEmpty()
    }

    @Test
    fun moreThanOnePageIsRead() = runTest {
        val dao = FakeEventDao()
        // Two pages, and under the held bound.
        val total = StoredFakeBsEventSource.PAGE_SIZE + 400
        dao.insertEvents(List(total) { row(now - 100_000 + it) })

        val events = source(dao).newest(total)

        assertThat(events).hasSize(total)
        assertThat(events.first().tsMs).isEqualTo(now - 100_000 + total - 1)
    }

    @Test
    fun aPageThatHasOneTimeStillEnds() = runTest {
        val dao = FakeEventDao()
        val sameMoment = now - 10_000
        dao.insertEvents(List(StoredFakeBsEventSource.PAGE_SIZE + 100) { row(sameMoment) })

        val events = source(dao).newest(1_000)

        // The first page is read and the loop moves on. It does not repeat the page without end.
        assertThat(events).hasSize(StoredFakeBsEventSource.PAGE_SIZE)
    }

    @Test
    fun theHeldSetHasABound() = runTest {
        val dao = FakeEventDao()
        val total = StoredFakeBsEventSource.MAX_HELD + 50
        dao.insertEvents(List(total) { row(now - 100_000 + it) })

        val events = source(dao).newest(total)

        assertThat(events).hasSize(StoredFakeBsEventSource.MAX_HELD)
        assertThat(events.last().tsMs).isEqualTo(now - 100_000 + 50)
    }

    @Test
    fun aFailedReadLeavesTheHeldEventsAndTheNextReadWorks() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - 2_000)))
        val failing = FailingOnce(dao)
        val source = source(failing)
        assertThat(source.newest(10)).hasSize(1)

        failing.failNext = true
        dao.insertEvents(listOf(row(now - 1_000)))
        val failure = runCatching { source.newest(10) }.exceptionOrNull()
        assertThat(failure).isInstanceOf(IllegalStateException::class.java)

        assertThat(source.newest(10).map { it.tsMs }).containsExactly(now - 1_000, now - 2_000).inOrder()
    }

    /** An event store that fails one range read when asked to. */
    private class FailingOnce(private val inner: FakeEventDao) : EventDao by inner {
        var failNext = false

        override suspend fun eventsBetween(
            fromMs: Long,
            toMs: Long,
            simId: Long?,
            types: Set<Int>?,
            limit: Int,
        ): List<EventRow> {
            if (failNext) {
                failNext = false
                error("The store read failed.")
            }
            return inner.eventsBetween(fromMs, toMs, simId, types, limit)
        }
    }
}
