package dev.nightjar.mast.store.events

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.SchemaMetaRow
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomEventDaoTest {
    private val db = EventsTestDatabase.create()
    private val dao = db.eventDao()

    @After
    fun close() = db.close()

    @Test
    fun upsertSimKeepsOneRowPerIccidHash() = runTest {
        val id = dao.upsertSim(sim())
        val again = dao.upsertSim(sim().copy(operatorName = "Test", slot = 1))
        assertThat(again).isEqualTo(id)
        assertThat(dao.sim(id)?.operatorName).isEqualTo("Test")
        assertThat(dao.sim(id)?.slot).isEqualTo(1)
        assertThat(dao.simByIccidHash("hash-a")?.id).isEqualTo(id)
        assertThat(dao.upsertSim(sim("hash-b"))).isNotEqualTo(id)
        assertThat(dao.simByIccidHash("hash-z")).isNull()
    }

    @Test
    fun upsertSimIgnoresACallerIdThatBelongsToAnotherSim() = runTest {
        val idA = dao.upsertSim(sim("hash-a"))
        val idB = dao.upsertSim(sim("hash-b").copy(id = idA))
        assertThat(idB).isNotEqualTo(idA)
        assertThat(dao.sim(idA)?.iccidHash).isEqualTo("hash-a")
        assertThat(dao.sim(idB)?.iccidHash).isEqualTo("hash-b")
        assertThat(dao.upsertSim(sim("hash-b").copy(id = idA, operatorName = "Test"))).isEqualTo(idB)
        assertThat(dao.sim(idA)?.operatorName).isNotEqualTo("Test")
        assertThat(dao.sim(idB)?.operatorName).isEqualTo("Test")
    }

    @Test
    fun upsertSimIgnoresAStaleIdThatMatchesNoRow() = runTest {
        val id = dao.upsertSim(sim("hash-a").copy(id = 9999))
        assertThat(id).isNotEqualTo(9999L)
        assertThat(dao.sim(9999)).isNull()
        assertThat(dao.sim(id)?.iccidHash).isEqualTo("hash-a")
        val again = dao.upsertSim(sim("hash-a").copy(id = 9999, slot = 1))
        assertThat(again).isEqualTo(id)
        assertThat(dao.sim(id)?.slot).isEqualTo(1)
    }

    @Test
    fun simIdForSlotPicksTheSimFirstSeenLastAtOrBeforeTheTime() = runTest {
        val a = dao.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 100, lastSeenMs = 100))
        val b = dao.upsertSim(sim("hash-b").copy(slot = 0, firstSeenMs = 200, lastSeenMs = 200))
        val c = dao.upsertSim(sim("hash-c").copy(slot = 1, firstSeenMs = 50, lastSeenMs = 50))
        dao.upsertSim(sim("hash-d").copy(slot = null, firstSeenMs = 10, lastSeenMs = 10))
        assertThat(dao.simIdForSlot(SimSlot(0), 99)).isNull()
        assertThat(dao.simIdForSlot(SimSlot(0), 100)).isEqualTo(a)
        assertThat(dao.simIdForSlot(SimSlot(0), 199)).isEqualTo(a)
        assertThat(dao.simIdForSlot(SimSlot(0), 200)).isEqualTo(b)
        assertThat(dao.simIdForSlot(SimSlot(0), Long.MAX_VALUE)).isEqualTo(b)
        assertThat(dao.simIdForSlot(SimSlot(1), 60)).isEqualTo(c)
        assertThat(dao.simIdForSlot(SimSlot(1), 49)).isNull()
        assertThat(dao.simIdForSlot(SimSlot(2), 1000)).isNull()
    }

    @Test
    fun simIdForSlotBreaksATieOnFirstSeenByHigherId() = runTest {
        dao.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 100))
        val b = dao.upsertSim(sim("hash-b").copy(slot = 0, firstSeenMs = 100))
        assertThat(dao.simIdForSlot(SimSlot(0), 100)).isEqualTo(b)
    }

    @Test
    fun simIdForSlotGivesNullForTheDeviceAndForARemovedSim() = runTest {
        dao.upsertSim(sim("hash-a").copy(slot = 0, firstSeenMs = 1))
        assertThat(dao.simIdForSlot(SimSlot.DEVICE, 1000)).isNull()
        dao.upsertSim(sim("hash-a").copy(slot = null, firstSeenMs = 1))
        assertThat(dao.simIdForSlot(SimSlot(0), 1000)).isNull()
    }

    @Test
    fun slotForSimIdGivesTheSlotOrNullForUnknownAndRemovedSims() = runTest {
        val a = dao.upsertSim(sim("hash-a").copy(slot = 1))
        val b = dao.upsertSim(sim("hash-b").copy(slot = null))
        assertThat(dao.slotForSimId(a)).isEqualTo(SimSlot(1))
        assertThat(dao.slotForSimId(b)).isNull()
        assertThat(dao.slotForSimId(9999)).isNull()
        assertThat(dao.slotForSimId(-1)).isNull()
        dao.upsertSim(sim("hash-a").copy(slot = null))
        assertThat(dao.slotForSimId(a)).isNull()
    }

    @Test
    fun simRowRoundTripsEveryColumn() = runTest {
        val row = sim().copy(subId = 3, slot = 0, operatorName = "Test", active = false, firstSeenMs = 5, lastSeenMs = 9)
        val id = dao.upsertSim(row)
        assertThat(dao.sim(id)).isEqualTo(row.copy(id = id))
    }

    @Test
    fun observeSimsEmitsCurrentThenEachChange() = runTest {
        dao.observeSims().test {
            assertThat(awaitItem()).isEmpty()
            dao.upsertSim(sim())
            assertThat(awaitItem().map { it.iccidHash }).containsExactly("hash-a")
            dao.upsertSim(sim("hash-b"))
            assertThat(awaitItem().map { it.iccidHash }).containsExactly("hash-a", "hash-b").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun putMetaReplacesTheValue() = runTest {
        assertThat(dao.meta(SchemaMetaRow.KEY_SCHEMA_VERSION)).isNull()
        dao.putMeta(SchemaMetaRow.KEY_SCHEMA_VERSION, "1")
        dao.putMeta(SchemaMetaRow.KEY_SCHEMA_VERSION, "2")
        assertThat(dao.meta(SchemaMetaRow.KEY_SCHEMA_VERSION)).isEqualTo("2")
    }

    @Test
    fun insertEventsIgnoresDuplicatesWithMinusOne() = runTest {
        val ids = dao.insertEvents(listOf(event(1, 10), event(2, 20), event(1, 30)))
        assertThat(ids).hasSize(3)
        assertThat(ids[0]).isGreaterThan(0L)
        assertThat(ids[1]).isGreaterThan(0L)
        assertThat(ids[2]).isEqualTo(-1L)
        assertThat(dao.insertEvents(listOf(event(1, 10, bootId = "boot-2"))).single()).isGreaterThan(0L)
        assertThat(dao.insertEvents(emptyList())).isEmpty()
        assertThat(dao.lastSeq("boot-1", 1)).isEqualTo(2L)
        assertThat(dao.lastSeq("boot-9", 1)).isNull()
    }

    @Test
    fun insertEventsWithUnknownSimFailsAndWritesNothing() = runTest {
        assertFailsWith<SQLiteConstraintException> {
            dao.insertEvents(listOf(event(1, 10), event(2, 20, simId = 99)))
        }
        assertThat(dao.eventsBetween(0, 1_000)).isEmpty()
    }

    @Test
    fun eventRowRoundTripsBlobsAndOptionalFields() = runTest {
        val simId = dao.upsertSim(sim())
        val row = event(1, 10, simId = simId, cellKey = "lte:001-01:1:2").copy(
            rawRefs = Blob.of(byteArrayOf(1, 2, 3)),
            qdbRef = "map-1",
        )
        val id = dao.insertEvents(listOf(row)).single()
        assertThat(dao.event(id)).isEqualTo(row.copy(id = id))
        val plain = dao.event(dao.insertEvents(listOf(event(2, 20))).single())
        assertThat(plain?.qdbRef).isNull()
        assertThat(plain?.rawRefs).isNull()
    }

    @Test
    fun eventsBetweenIsHalfOpenAndFilters() = runTest {
        val a = dao.upsertSim(sim("hash-a"))
        val b = dao.upsertSim(sim("hash-b"))
        dao.insertEvents(
            listOf(
                event(1, 10, simId = a, type = 1),
                event(2, 20, simId = b, type = 2),
                event(3, 30, simId = a, type = 2),
                event(4, 40, simId = a, type = 1),
            ),
        )
        assertThat(dao.eventsBetween(10, 40).map { it.seq }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(dao.eventsBetween(0, 100, simId = a).map { it.seq }).containsExactly(1L, 3L, 4L).inOrder()
        assertThat(dao.eventsBetween(0, 100, types = setOf(2)).map { it.seq }).containsExactly(2L, 3L).inOrder()
        assertThat(dao.eventsBetween(0, 100, simId = a, types = setOf(2)).map { it.seq }).containsExactly(3L)
        assertThat(dao.eventsBetween(0, 100, types = emptySet())).isEmpty()
        assertThat(dao.eventsBetween(0, 100, limit = 2).map { it.seq }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun eventsWithTheSameTimeAreOrderedById() = runTest {
        val ids = dao.insertEvents(listOf(event(1, 10), event(2, 10), event(3, 10)))
        assertThat(dao.eventsBetween(0, 100).map { it.id }).containsExactlyElementsIn(ids).inOrder()
    }

    @Test
    fun eventsByIdsOrdersByTimeAndSkipsUnknownIds() = runTest {
        val ids = dao.insertEvents(listOf(event(1, 30), event(2, 10), event(3, 20)))
        val result = dao.eventsByIds(listOf(ids[0], 999L, ids[1], ids[0]))
        assertThat(result.map { it.seq }).containsExactly(2L, 1L).inOrder()
        assertThat(dao.eventsByIds(emptyList())).isEmpty()
    }

    @Test
    fun eventsByIdsReadsListsLongerThanOneChunk() = runTest {
        val count = MAX_IN_LIST * 2 + 5
        val ids = dao.insertEvents((1..count).map { event(it.toLong(), it.toLong()) })
        val result = dao.eventsByIds(ids.reversed())
        assertThat(result).hasSize(count)
        assertThat(result.map { it.tsMs }).isInOrder()
    }

    @Test
    fun eventsForCellUsesCellAndRange() = runTest {
        val cell = "lte:001-01:1:2"
        dao.insertEvents(
            listOf(
                event(1, 10, cellKey = cell),
                event(2, 20, cellKey = "lte:001-01:1:3"),
                event(3, 30, cellKey = cell),
                event(4, 40, cellKey = cell),
            ),
        )
        assertThat(dao.eventsForCell(cell, 10, 40).map { it.seq }).containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun observeLatestEmitsNewestFirst() = runTest {
        dao.insertEvents(listOf(event(1, 10), event(2, 30), event(3, 20)))
        dao.observeLatest(2).test {
            assertThat(awaitItem().map { it.seq }).containsExactly(2L, 3L).inOrder()
            dao.insertEvents(listOf(event(4, 40)))
            assertThat(awaitItem().map { it.seq }).containsExactly(4L, 2L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
