package dev.nightjar.mast.store.publicdata

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomDownloadLogDaoTest {
    private val db = PublicDataTestDatabase.create()
    private val dao = db.downloadLogDao()

    @After
    fun close() = db.close()

    @Test
    fun sentRequestRoundTripsEveryColumn() = runTest {
        val row = download(100)
        val id = dao.insert(row)
        assertThat(dao.between(0, 1_000).single()).isEqualTo(row.copy(id = id))
        assertThat(row.method).isEqualTo("GET")
        assertThat(row.bytesOut).isEqualTo(0L)
    }

    @Test
    fun blockedRequestKeepsNullStatusAndReason() = runTest {
        val row = download(100).copy(
            status = null,
            durationMs = null,
            regionBox = null,
            blockedReason = "host not allowed",
        )
        val id = dao.insert(row)
        val stored = dao.between(0, 1_000).single()
        assertThat(stored).isEqualTo(row.copy(id = id))
        assertThat(stored.status).isNull()
    }

    @Test
    fun betweenIsHalfOpenAndOrderedByTimeThenId() = runTest {
        dao.insert(download(30, jobId = "c"))
        dao.insert(download(10, jobId = "a"))
        dao.insert(download(20, jobId = "b1"))
        dao.insert(download(20, jobId = "b2"))
        assertThat(dao.between(10, 30).map { it.jobId }).containsExactly("a", "b1", "b2").inOrder()
        assertThat(dao.between(31, 100)).isEmpty()
    }

    @Test
    fun observeRecentEmitsTheNewestRequestsFirstUpToTheLimit() = runTest {
        dao.observeRecent(2).test {
            assertThat(awaitItem()).isEmpty()
            dao.insert(download(10, jobId = "a"))
            assertThat(awaitItem().map { it.jobId }).containsExactly("a")
            dao.insert(download(20, jobId = "b"))
            assertThat(awaitItem().map { it.jobId }).containsExactly("b", "a").inOrder()
            dao.insert(download(30, jobId = "c"))
            assertThat(awaitItem().map { it.jobId }).containsExactly("c", "b").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
