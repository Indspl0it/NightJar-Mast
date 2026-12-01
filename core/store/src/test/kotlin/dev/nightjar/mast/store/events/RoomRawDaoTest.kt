package dev.nightjar.mast.store.events

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.RawSliceState
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomRawDaoTest {
    private val db = EventsTestDatabase.create()
    private val dao = db.rawDao()

    @After
    fun close() = db.close()

    @Test
    fun insertFramesIgnoresDuplicateRingReferencesPerBoot() = runTest {
        val ids = dao.insertFrames(listOf(frame(1, 10), frame(2, 20), frame(1, 30)))
        assertThat(ids[0]).isGreaterThan(0L)
        assertThat(ids[1]).isGreaterThan(0L)
        assertThat(ids[2]).isEqualTo(-1L)
        assertThat(dao.insertFrames(listOf(frame(1, 10, bootId = "boot-2"))).single()).isGreaterThan(0L)
        assertThat(dao.insertFrames(emptyList())).isEmpty()
    }

    @Test
    fun frameRowRoundTripsEveryColumn() = runTest {
        val row = frame(7, 10).copy(identifierBearing = true, available = false, logCode = null, bytes = null)
        val id = dao.insertFrames(listOf(row)).single()
        assertThat(dao.framesBetween(0, 100).single()).isEqualTo(row.copy(id = id))
        val full = frame(8, 20)
        val fullId = dao.insertFrames(listOf(full)).single()
        val stored = dao.framesByRefs("boot-1", listOf(8L)).single()
        assertThat(stored).isEqualTo(full.copy(id = fullId))
        assertThat(stored.identifierBearing).isFalse()
        assertThat(stored.available).isTrue()
    }

    @Test
    fun framesByRefsMatchesBootAndRefsOrderedByTime() = runTest {
        dao.insertFrames(listOf(frame(1, 30), frame(2, 10), frame(3, 20), frame(2, 5, bootId = "boot-2")))
        val result = dao.framesByRefs("boot-1", listOf(1L, 2L, 9L))
        assertThat(result.map { it.rawRef }).containsExactly(2L, 1L).inOrder()
        assertThat(dao.framesByRefs("boot-1", emptyList())).isEmpty()
    }

    @Test
    fun framesByRefsReadsListsLongerThanOneChunk() = runTest {
        val count = MAX_IN_LIST + 10
        dao.insertFrames((1..count).map { frame(it.toLong(), it.toLong()) })
        assertThat(dao.framesByRefs("boot-1", (1..count).map { it.toLong() })).hasSize(count)
    }

    @Test
    fun framesBetweenIsHalfOpen() = runTest {
        dao.insertFrames(listOf(frame(1, 10), frame(2, 20), frame(3, 30)))
        assertThat(dao.framesBetween(10, 30).map { it.rawRef }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun updateSliceReplacesTheRowAndReportsMissingSlices() = runTest {
        val id = dao.insertSlice(slice(0, 100))
        val done = dao.slice(id)!!.copy(state = RawSliceState.COMPLETE, sizeBytes = 500)
        assertThat(dao.updateSlice(done)).isTrue()
        assertThat(dao.slice(id)).isEqualTo(done)
        assertThat(dao.updateSlice(done.copy(id = 999))).isFalse()
        assertThat(dao.slice(999)).isNull()
    }

    @Test
    fun slicesBetweenReturnsOverlappingSlicesByStart() = runTest {
        dao.insertSlice(slice(200, 300))
        dao.insertSlice(slice(0, 50))
        dao.insertSlice(slice(100, 150))
        dao.insertSlice(slice(400, 500))
        // A slice that ends exactly at the range start overlaps it. One that starts at the end does not.
        val result = dao.slicesBetween(150, 400)
        assertThat(result.map { it.fromMs }).containsExactly(100L, 200L).inOrder()
    }

    @Test
    fun sliceWithUnknownIncidentFails() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.insertSlice(slice(0, 100, incidentId = 42)) }
    }

    @Test
    fun deletingTheIncidentUnlinksItsSlices() = runTest {
        db.insertIncident(1)
        val linked = dao.insertSlice(slice(0, 100, sizeBytes = 300, incidentId = 1))
        dao.insertSlice(slice(100, 200, sizeBytes = 50))
        assertThat(dao.slicesForIncident(1).map { it.id }).containsExactly(linked)
        assertThat(dao.unpinnedSliceBytes()).isEqualTo(50L)

        db.deleteIncident(1)

        assertThat(dao.slice(linked)?.incidentId).isNull()
        assertThat(dao.slicesForIncident(1)).isEmpty()
        assertThat(dao.unpinnedSliceBytes()).isEqualTo(350L)
    }

    @Test
    fun unpinnedSliceBytesIsZeroWhenEmpty() = runTest {
        assertThat(dao.unpinnedSliceBytes()).isEqualTo(0L)
    }

    @Test
    fun observeSlicesEmitsNewestFirst() = runTest {
        dao.observeSlices().test {
            assertThat(awaitItem()).isEmpty()
            dao.insertSlice(slice(0, 100, createdMs = 100))
            assertThat(awaitItem().map { it.createdMs }).containsExactly(100L)
            dao.insertSlice(slice(100, 200, createdMs = 200))
            assertThat(awaitItem().map { it.createdMs }).containsExactly(200L, 100L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
