package dev.nightjar.mast.store.read.cells

import androidx.paging.PagingConfig
import androidx.paging.PagingSource.LoadResult
import androidx.paging.testing.TestPager
import androidx.paging.testing.asSnapshot
import dev.nightjar.mast.store.api.CellHistory
import dev.nightjar.mast.store.api.CellHistoryDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest

class CellHistoryRepositoryTest {

    private val store = FakeStore()
    private val repository = CellHistoryRepository(store.cellHistoryDao) { NOW }
    private val config = PagingConfig(pageSize = 2, initialLoadSize = 2, enablePlaceholders = false)

    private fun cell(
        key: String,
        firstSeenMs: Long,
        lastSeenMs: Long,
        incidents: Int = 0,
    ) = CellRow(
        cellKey = key,
        netType = "lte",
        mcc = 1,
        mnc = 1,
        tacLac = 4_660,
        cid = 123_456,
        pci = 17,
        arfcn = 1_300,
        band = "B3",
        firstSeenMs = firstSeenMs,
        lastSeenMs = lastSeenMs,
        approxLat = 10.5,
        approxLon = 20.25,
        approxAccM = 150.0,
        incidentCount = incidents,
    )

    private suspend fun seed() {
        // Old and known, seen recently.
        store.cellDao.upsertCell(cell("lte:001-01:a", NOW - 30 * DAY, NOW - HOUR))
        // New this week, with an incident.
        store.cellDao.upsertCell(cell("lte:001-01:b", NOW - 2 * DAY, NOW - 2 * HOUR, incidents = 2))
        // New this week.
        store.cellDao.upsertCell(cell("lte:001-01:c", NOW - DAY, NOW - 3 * HOUR))
        // Old, last seen long ago, with an incident.
        store.cellDao.upsertCell(cell("lte:001-01:d", NOW - 60 * DAY, NOW - 20 * DAY, incidents = 1))
    }

    // TestPager.append() and prepend() give null when there is no page in that direction; assertIs fails on null.
    private fun keys(result: LoadResult<Int, CellHistoryItem>?): List<String> =
        assertIs<LoadResult.Page<Int, CellHistoryItem>>(result).data.map { it.cellKey }

    // ---- Paging --------------------------------------------------------------------------------

    @Test
    fun allCellsPageMostRecentFirst() = runTest {
        seed()
        val pager = TestPager(config, repository.pagingSource(CellQuery()))

        val first = assertIs<LoadResult.Page<Int, CellHistoryItem>>(pager.refresh())
        assertEquals(listOf("lte:001-01:a", "lte:001-01:b"), first.data.map { it.cellKey })
        assertNull(first.prevKey)
        assertEquals(2, first.nextKey)

        val second = assertIs<LoadResult.Page<Int, CellHistoryItem>>(pager.append())
        assertEquals(listOf("lte:001-01:c", "lte:001-01:d"), second.data.map { it.cellKey })
        assertNull(second.nextKey)
    }

    @Test
    fun refreshFromTheMiddleCanPrepend() = runTest {
        seed()
        val pager = TestPager(config, repository.pagingSource(CellQuery()))
        assertEquals(listOf("lte:001-01:c", "lte:001-01:d"), keys(pager.refresh(initialKey = 2)))
        assertEquals(listOf("lte:001-01:a", "lte:001-01:b"), keys(pager.prepend()))
    }

    @Test
    fun keyPastTheEndGivesAnEmptyLastPage() = runTest {
        seed()
        val page = TestPager(config, repository.pagingSource(CellQuery())).refresh(initialKey = 99)
        val last = assertIs<LoadResult.Page<Int, CellHistoryItem>>(page)
        assertTrue(last.data.isEmpty())
        assertNull(last.nextKey)
    }

    @Test
    fun filtersSelectNewAndAlertCells() = runTest {
        seed()
        val big = PagingConfig(pageSize = 10, enablePlaceholders = false)
        val new = TestPager(big, repository.pagingSource(CellQuery(CellFilter.NEW))).refresh()
        assertEquals(listOf("lte:001-01:b", "lte:001-01:c"), keys(new))
        val alerts = TestPager(big, repository.pagingSource(CellQuery(CellFilter.ALERTS))).refresh()
        assertEquals(listOf("lte:001-01:b", "lte:001-01:d"), keys(alerts))
    }

    @Test
    fun windowLimitsCellsAndMovesTheStartOfNew() = runTest {
        seed()
        val big = PagingConfig(pageSize = 10, enablePlaceholders = false)
        val today = NOW - 12 * HOUR
        val all = TestPager(big, repository.pagingSource(CellQuery(CellFilter.ALL, today))).refresh()
        assertEquals(listOf("lte:001-01:a", "lte:001-01:b", "lte:001-01:c"), keys(all))
        // No cell was first seen in the last 12 hours.
        val new = TestPager(big, repository.pagingSource(CellQuery(CellFilter.NEW, today))).refresh()
        assertTrue(keys(new).isEmpty())
        val week = NOW - 7 * DAY
        val newThisWeek = TestPager(big, repository.pagingSource(CellQuery(CellFilter.NEW, week))).refresh()
        assertEquals(listOf("lte:001-01:b", "lte:001-01:c"), keys(newThisWeek))
    }

    @Test
    fun pagesOfOneSourceUseOneSnapshotAndInvalidateMakesANewOne() = runTest {
        seed()
        val source = repository.pagingSource(CellQuery())
        val pager = TestPager(config, source)
        pager.refresh()
        store.cellDao.upsertCell(cell("lte:001-01:e", NOW - DAY, NOW))
        // The second page still comes from the first snapshot.
        assertEquals(listOf("lte:001-01:c", "lte:001-01:d"), keys(pager.append()))

        repository.invalidate()
        assertTrue(source.invalid)
        val fresh = TestPager(config, repository.pagingSource(CellQuery())).refresh()
        assertEquals(listOf("lte:001-01:e", "lte:001-01:a"), keys(fresh))
    }

    @Test
    fun readErrorGivesAnErrorResultAndTheNextLoadTriesAgain() = runTest {
        val dao = FlakyDao(store.cellHistoryDao)
        seed()
        val source = CellHistoryRepository(dao) { NOW }.pagingSource(CellQuery())
        assertIs<LoadResult.Error<Int, CellHistoryItem>>(TestPager(config, source).refresh())
        dao.fail = false
        // A TestPager refreshes once, so a second one loads from the same source.
        assertEquals(listOf("lte:001-01:a", "lte:001-01:b"), keys(TestPager(config, source).refresh()))
    }

    @Test
    fun pagerFlowGivesTheFirstPages() = runTest {
        seed()
        val items = repository.pager(CellQuery(CellFilter.ALERTS), pageSize = 1).asSnapshot()
        assertEquals(listOf("lte:001-01:b", "lte:001-01:d"), items.map { it.cellKey })
    }

    // ---- Counts --------------------------------------------------------------------------------

    @Test
    fun countsMatchTheFilters() = runTest {
        seed()
        assertEquals(CellCounts(all = 4, new = 2, alerts = 2, truncated = false), repository.counts())
        assertEquals(CellCounts(all = 3, new = 2, alerts = 1, truncated = false), repository.counts(NOW - 7 * DAY))
        val empty = CellHistoryRepository(FakeStore().cellHistoryDao) { NOW }
        assertEquals(CellCounts(0, 0, 0, truncated = false), empty.counts())
    }

    // ---- Mapping -------------------------------------------------------------------------------

    @Test
    fun rowMapsToAllFields() {
        val item = CellHistoryRepository.toItem(cell("lte:001-01:a", NOW - DAY, NOW, incidents = 3))
        assertEquals(
            CellHistoryItem(
                cellKey = "lte:001-01:a",
                netType = "lte",
                plmn = Plmn(1, 1),
                areaCode = 4_660,
                cellId = 123_456,
                pci = 17,
                arfcn = 1_300,
                band = "B3",
                firstSeenMs = NOW - DAY,
                lastSeenMs = NOW,
                location = ApproxLocation(10.5, 20.25, 150.0),
                incidentCount = 3,
            ),
            item,
        )
    }

    @Test
    fun invalidValuesBecomeNotKnown() {
        val bad = cell("lte:001-01:a", NOW, NOW - DAY, incidents = -4).copy(
            mcc = 1_000,
            tacLac = -1,
            cid = -1,
            pci = -1,
            arfcn = -1,
            band = " ",
            approxLat = 95.0,
        )
        val item = CellHistoryRepository.toItem(bad)
        assertNull(item?.plmn)
        assertNull(item?.areaCode)
        assertNull(item?.cellId)
        assertNull(item?.pci)
        assertNull(item?.arfcn)
        assertNull(item?.band)
        assertNull(item?.location)
        assertEquals(0, item?.incidentCount)
        // Times in the wrong order are swapped, so the last time is never before the first.
        assertEquals(NOW - DAY, item?.firstSeenMs)
        assertEquals(NOW, item?.lastSeenMs)

        val nan = cell("lte:001-01:a", NOW, NOW).copy(approxLon = Double.NaN)
        assertNull(CellHistoryRepository.toItem(nan)?.location)
        val noAccuracy = cell("lte:001-01:a", NOW, NOW).copy(approxAccM = -3.0)
        assertEquals(ApproxLocation(10.5, 20.25, null), CellHistoryRepository.toItem(noAccuracy)?.location)
        assertNull(CellHistoryRepository.toItem(cell(" ", NOW, NOW)))
    }

    @Test
    fun routeValuesMapToFilters() {
        assertEquals(CellFilter.ALL, CellFilter.fromRoute("all"))
        assertEquals(CellFilter.NEW, CellFilter.fromRoute("new"))
        assertEquals(CellFilter.ALERTS, CellFilter.fromRoute("alerts"))
        assertEquals(CellFilter.ALL, CellFilter.fromRoute("unknown"))
        assertEquals(CellFilter.ALL, CellFilter.fromRoute(null))
    }

    /** A DAO that fails while [fail] is true. */
    private class FlakyDao(private val real: CellHistoryDao) : CellHistoryDao {
        var fail = true

        override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): CellHistory? =
            real.history(cellKey, fromMs, toMs)

        override fun observeHistory(cellKey: String, fromMs: Long, toMs: Long): Flow<CellHistory?> = flowOf(null)

        override suspend fun recentCells(limit: Int): List<CellRow> {
            if (fail) throw IllegalStateException("database closed")
            return real.recentCells(limit)
        }
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
        const val DAY = 24 * HOUR
        const val NOW = 1_000L * DAY
    }
}
