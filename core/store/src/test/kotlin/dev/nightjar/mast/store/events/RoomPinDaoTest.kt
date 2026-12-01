package dev.nightjar.mast.store.events

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.PinnedEventRow
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomPinDaoTest {
    private val db = EventsTestDatabase.create()
    private val dao = db.pinDao()
    private val events = db.eventDao()

    @After
    fun close() = db.close()

    @Test
    fun insertAndDeletePin() = runTest {
        val simId = events.upsertSim(sim())
        val row = pin(0, 100, simId = simId)
        val id = dao.insertPin(row)
        assertThat(dao.pinsOverlapping(0, 1_000)).containsExactly(row.copy(id = id))
        assertThat(dao.deletePin(id)).isTrue()
        assertThat(dao.deletePin(id)).isFalse()
        assertThat(dao.pinsOverlapping(0, 1_000)).isEmpty()
    }

    @Test
    fun pinWithUnknownSimOrIncidentFails() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.insertPin(pin(0, 100, simId = 7)) }
        assertFailsWith<SQLiteConstraintException> { dao.insertPin(pin(0, 100, incidentId = 7)) }
    }

    @Test
    fun pinsOverlappingUsesTheSharedOverlapRuleAndOrdersByStart() = runTest {
        dao.insertPin(pin(200, 300))
        dao.insertPin(pin(0, 50))
        dao.insertPin(pin(100, 150))
        dao.insertPin(pin(400, 500))
        val result = dao.pinsOverlapping(150, 400)
        assertThat(result.map { it.fromMs }).containsExactly(100L, 200L).inOrder()
    }

    @Test
    fun observePinsEmitsCurrentThenEachChange() = runTest {
        dao.observePins().test {
            assertThat(awaitItem()).isEmpty()
            val id = dao.insertPin(pin(100, 200))
            assertThat(awaitItem().map { it.id }).containsExactly(id)
            dao.insertPin(pin(0, 50))
            assertThat(awaitItem().map { it.fromMs }).containsExactly(0L, 100L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun pinnedEventsIgnoreDuplicatePairs() = runTest {
        db.insertIncident(1)
        val ids = events.insertEvents(listOf(event(1, 10), event(2, 20), event(3, 30)))
        dao.insertPinnedEvents(listOf(PinnedEventRow(1, ids[2]), PinnedEventRow(1, ids[0])))
        dao.insertPinnedEvents(listOf(PinnedEventRow(1, ids[0])))
        dao.insertPinnedEvents(emptyList())
        assertThat(dao.pinnedEventIds(1)).containsExactly(ids[0], ids[2]).inOrder()
        assertThat(dao.isEventPinned(ids[0])).isTrue()
        assertThat(dao.isEventPinned(ids[1])).isFalse()
    }

    @Test
    fun pinnedEventWithUnknownEventOrIncidentFails() = runTest {
        db.insertIncident(1)
        val eventId = events.insertEvents(listOf(event(1, 10))).single()
        assertFailsWith<SQLiteConstraintException> { dao.insertPinnedEvents(listOf(PinnedEventRow(1, 999))) }
        assertFailsWith<SQLiteConstraintException> { dao.insertPinnedEvents(listOf(PinnedEventRow(2, eventId))) }
        assertThat(dao.pinnedEventIds(1)).isEmpty()
    }

    @Test
    fun deletingTheIncidentDeletesItsPinsAndPinnedEvents() = runTest {
        db.insertIncident(1)
        db.insertIncident(2)
        val eventId = events.insertEvents(listOf(event(1, 10))).single()
        dao.insertPin(pin(0, 100, incidentId = 1))
        val other = dao.insertPin(pin(0, 100, incidentId = 2))
        val user = dao.insertPin(pin(0, 100))
        dao.insertPinnedEvents(listOf(PinnedEventRow(1, eventId)))

        db.deleteIncident(1)

        assertThat(dao.pinsForIncident(1)).isEmpty()
        assertThat(dao.pinsForIncident(2).map { it.id }).containsExactly(other)
        assertThat(dao.pinsOverlapping(0, 1_000).map { it.id }).containsExactly(other, user).inOrder()
        assertThat(dao.pinnedEventIds(1)).isEmpty()
        assertThat(dao.isEventPinned(eventId)).isFalse()
        assertThat(events.event(eventId)).isNotNull()
    }

    @Test
    fun deletingTheEventDeletesItsPinnedEventRows() = runTest {
        db.insertIncident(1)
        val eventId = events.insertEvents(listOf(event(1, 10))).single()
        dao.insertPinnedEvents(listOf(PinnedEventRow(1, eventId)))

        db.openHelper.writableDatabase.execSQL("DELETE FROM events WHERE id = ?", arrayOf<Any>(eventId))

        assertThat(dao.isEventPinned(eventId)).isFalse()
        assertThat(dao.pinnedEventIds(1)).isEmpty()
    }
}
