package dev.nightjar.mast.downloader.report

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.time.Duration.Companion.days

class DownloadLogRepositoryTest {

    private val dao = FakeDownloadLogDao()

    private fun repository(nowMs: () -> Long = { NOW_MS }) =
        DownloadLogRepository(dao, nowMs)

    @Test
    fun totalsComeFirstThenAfterEachChange() = runTest {
        dao.insert(logRow(daysAgo = 1.0, bytesIn = 10))

        repository().totals().test {
            assertThat(awaitItem()?.get("tiles")).isEqualTo(PurposeTotals(1, 10, 0, 0))
            dao.insert(logRow(daysAgo = 0.0, bytesIn = 5, blockedReason = "allow_list"))
            assertThat(awaitItem()?.get("tiles")).isEqualTo(PurposeTotals(2, 15, 0, 1))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theTotalsWindowMovesWithTheClockAtTheNextRead() = runTest {
        var now = NOW_MS
        dao.insert(logRow(daysAgo = 29.0))
        val repository = repository(nowMs = { now })

        repository.totals().test {
            assertThat(awaitItem()?.get("tiles")?.requests).isEqualTo(1)
            now = NOW_MS + 2.days.inWholeMilliseconds
            // No timer moves the window: an open screen keeps its value until the log changes.
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
        repository.totals().test {
            assertThat(awaitItem()?.get("tiles")).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aLogThatCannotBeReadGivesTotalsThatAreNotKnown() = runTest {
        val failing = object : DownloadLogDao {
            override suspend fun insert(row: DownloadRow): Long = error("not used")
            override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> =
                throw IllegalStateException("The database is closed.")
            override fun observeRecent(limit: Int): Flow<List<DownloadRow>> = flowOf(emptyList())
        }

        DownloadLogRepository(failing, { NOW_MS }).totals().test {
            assertThat(awaitItem()).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theLogIsReadWithNoNetwork() = runTest {
        // The repository takes only the local log: it has no HTTP client to call.
        dao.insert(logRow(daysAgo = 2.0))

        repository().totals().test {
            assertThat(awaitItem()).isNotNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aJobHeaderStartsEachRunOfOneJob() {
        val a1 = logRow(jobId = "a").copy(id = 1)
        val a2 = logRow(jobId = "a").copy(id = 2)
        val b1 = logRow(jobId = "b", purpose = "unknown").copy(id = 3)

        assertThat(jobHeaderBetween(null, a1)).isEqualTo(DownloadLogItem.JobHeader("a", "tiles", a1.tsMs, 1))
        assertThat(jobHeaderBetween(a1, a2)).isNull()
        assertThat(jobHeaderBetween(a2, b1)?.jobId).isEqualTo("b")
        assertThat(jobHeaderBetween(b1, null)).isNull()
        assertThat(jobHeaderBetween(null, null)).isNull()
    }

    @Test
    fun itemKeysAreUnique() {
        val header = DownloadLogItem.JobHeader("a", "tiles", 0, firstRowId = 1)
        val request = DownloadLogItem.Request(logRow().copy(id = 1))

        assertThat(header.key).isNotEqualTo(request.key)
    }
}
