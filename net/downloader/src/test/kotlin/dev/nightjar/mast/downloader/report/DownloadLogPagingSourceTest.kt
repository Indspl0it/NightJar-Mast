package dev.nightjar.mast.downloader.report

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.fake.FakeDownloadLogDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DownloadLogPagingSourceTest {

    private val dao = FakeDownloadLogDao()

    private fun source(maxPageRows: Int = 500, maxQueries: Int = 64) =
        DownloadLogPagingSource(dao, { NOW_MS }, maxPageRows, maxQueries)

    private fun refresh(key: Long? = null) = LoadParams.Refresh(key, loadSize = 50, placeholdersEnabled = false)

    private fun append(key: Long) = LoadParams.Append(key, loadSize = 50, placeholdersEnabled = false)

    private fun prepend(key: Long) = LoadParams.Prepend(key, loadSize = 50, placeholdersEnabled = false)

    private fun LoadResult<Long, DownloadRow>.page(): LoadResult.Page<Long, DownloadRow> =
        this as? LoadResult.Page ?: error("Expected a page, got $this")

    /** Loads from the top until the end and returns every row in list order. */
    private suspend fun DownloadLogPagingSource.all(): List<DownloadRow> {
        val rows = ArrayList<DownloadRow>()
        var page = load(refresh()).page()
        rows += page.data
        var guard = 0
        while (true) {
            val next = page.nextKey ?: break
            page = load(append(next)).page()
            rows += page.data
            guard++
            check(guard < 1_000) { "The paging never ended." }
        }
        return rows
    }

    @Test
    fun anEmptyLogGivesOneEmptyPageThatEnds() = runTest {
        val rows = source().all()

        assertThat(rows).isEmpty()
    }

    @Test
    fun theTopPageHasTheNewestRowsFirst() = runTest {
        dao.insert(logRow(daysAgo = 0.5, jobId = "a"))
        dao.insert(logRow(daysAgo = 0.1, jobId = "b"))

        val page = source().load(refresh()).page()

        assertThat(page.data.map { it.jobId }).containsExactly("b", "a").inOrder()
        assertThat(page.prevKey).isNull()
    }

    @Test
    fun pagingReachesEveryRowOnceAcrossQuietSpans() = runTest {
        listOf(-1.0, 0.2, 5.0, 40.0, 200.0, 2_000.0).forEach { dao.insert(logRow(daysAgo = it, jobId = "d$it")) }

        val rows = source().all()

        assertThat(rows.map { it.jobId })
            .containsExactly("d-1.0", "d0.2", "d5.0", "d40.0", "d200.0", "d2000.0")
            .inOrder()
    }

    @Test
    fun aDenseSpanIsSplitIntoSmallerPages() = runTest {
        repeat(12) { dao.insert(logRow(daysAgo = 0.5 + it / 1_000.0, jobId = "j$it")) }

        val first = source(maxPageRows = 4).load(refresh()).page()
        val all = source(maxPageRows = 4).all()

        assertThat(first.data.size).isAtMost(4)
        assertThat(all).hasSize(12)
        assertThat(all.map { it.tsMs }).isInOrder(Comparator.reverseOrder<Long>())
    }

    @Test
    fun rowsWithTheSameTimeStayInOnePage() = runTest {
        repeat(6) { dao.insert(logRow(daysAgo = 1.0, jobId = "same$it")) }

        val all = source(maxPageRows = 2).all()

        assertThat(all).hasSize(6)
    }

    @Test
    fun theReadBudgetStillMovesForward() = runTest {
        dao.insert(logRow(daysAgo = 300.0, jobId = "old"))

        val all = source(maxQueries = 1).all()

        assertThat(all.map { it.jobId }).containsExactly("old")
    }

    @Test
    fun prependLoadsTheNewerRowsAboveARefreshKey() = runTest {
        dao.insert(logRow(daysAgo = 3.0, jobId = "older"))
        val anchor = logRow(daysAgo = 2.0, jobId = "anchor")
        dao.insert(anchor)
        dao.insert(logRow(daysAgo = 1.0, jobId = "newer"))
        val key = anchor.tsMs + 1

        val refreshed = source().load(refresh(key)).page()
        val above = source().load(prepend(refreshed.prevKey ?: error("No previous key"))).page()

        assertThat(refreshed.data.first().jobId).isEqualTo("anchor")
        assertThat(refreshed.data.map { it.jobId }).doesNotContain("newer")
        assertThat(above.data.map { it.jobId }).contains("newer")
        assertThat(above.data.map { it.jobId }).doesNotContain("anchor")
    }

    @Test
    fun theRefreshKeyKeepsTheAnchorRowInView() = runTest {
        val row = logRow(daysAgo = 2.0).copy(id = 9)
        val page = LoadResult.Page<Long, DownloadRow>(data = listOf(row), prevKey = null, nextKey = null)
        val state =
            PagingState(
                listOf(page),
                anchorPosition = 0,
                config = PagingConfig(pageSize = 10),
                leadingPlaceholderCount = 0,
            )

        assertThat(source().getRefreshKey(state)).isEqualTo(row.tsMs + 1)
        assertThat(source().getRefreshKey(PagingState(listOf(page), null, PagingConfig(10), 0))).isNull()
    }

    @Test
    fun aDatabaseErrorGivesAnErrorResult() = runTest {
        val failing = object : DownloadLogDao {
            override suspend fun insert(row: DownloadRow): Long = error("not used")
            override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> =
                throw IllegalStateException("The database is closed.")
            override fun observeRecent(limit: Int): Flow<List<DownloadRow>> = flowOf(emptyList())
        }

        val result = DownloadLogPagingSource(failing, { NOW_MS }).load(refresh())

        assertThat(result).isInstanceOf(PagingSource.LoadResult.Error::class.java)
    }
}
