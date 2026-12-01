package dev.nightjar.mast.store.read.cells

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import dev.nightjar.mast.store.api.CellHistoryDao
import dev.nightjar.mast.store.api.CellRow
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.flow.Flow

/**
 * The cell history read model for the map screen.
 *
 * [pagingSource] and [pager] give the cells of a [CellQuery], the most recently seen first, as a
 * Paging 3 source. [counts] gives the numbers for the filter chips.
 *
 * Each paging source reads one bounded snapshot of at most [MAX_CELLS] cells when it loads its
 * first page, and pages through that snapshot. The source does not watch the store. Call
 * [invalidate] when the cells change, or refresh the paging data. Then Paging makes a new source
 * with a new snapshot.
 *
 * Follow-up: the DAO has only a "most recent cells" query. A keyset query with the filter in SQL
 * would let each page read only its own rows.
 */
class CellHistoryRepository(
    private val cells: CellHistoryDao,
    private val nowMs: () -> Long,
) {
    private val liveSources = CopyOnWriteArraySet<PagingSource<Int, CellHistoryItem>>()

    /** A new paging source for [query]. Paging calls this for each new generation. */
    fun pagingSource(query: CellQuery): PagingSource<Int, CellHistoryItem> {
        val source = CellHistoryPagingSource { snapshot(query) }
        liveSources += source
        source.registerInvalidatedCallback { liveSources -= source }
        return source
    }

    /** The paging data of [query], with pages of [pageSize] cells and no placeholders. */
    fun pager(query: CellQuery, pageSize: Int = DEFAULT_PAGE_SIZE): Flow<PagingData<CellHistoryItem>> {
        val size = pageSize.coerceIn(1, MAX_PAGE_SIZE)
        return Pager(
            config = PagingConfig(pageSize = size, initialLoadSize = size * 2, enablePlaceholders = false),
            pagingSourceFactory = { pagingSource(query) },
        ).flow
    }

    /** Makes every live paging source load again from the store. */
    fun invalidate() {
        liveSources.forEach { it.invalidate() }
    }

    /** The counts of all, new and alert cells for the window that starts at [sinceMs]. */
    suspend fun counts(sinceMs: Long? = null): CellCounts {
        val (rows, truncated) = readCells()
        val items = rows.inWindow(sinceMs)
        val newSince = newSince(sinceMs)
        return CellCounts(
            all = items.size,
            new = items.count { it.isNew(newSince) },
            alerts = items.count { it.isAlert() },
            truncated = truncated,
        )
    }

    // ---- Parts ---------------------------------------------------------------------------------

    private suspend fun snapshot(query: CellQuery): List<CellHistoryItem> {
        val items = readCells().first.inWindow(query.sinceMs)
        val newSince = newSince(query.sinceMs)
        return when (query.filter) {
            CellFilter.ALL -> items
            CellFilter.NEW -> items.filter { it.isNew(newSince) }
            CellFilter.ALERTS -> items.filter { it.isAlert() }
        }
    }

    /** The mapped cells, most recently seen first, and true when the store has more. */
    private suspend fun readCells(): Pair<List<CellHistoryItem>, Boolean> {
        val rows = cells.recentCells(MAX_CELLS)
        val items = rows.mapNotNull(::toItem)
            .sortedWith(compareByDescending<CellHistoryItem> { it.lastSeenMs }.thenBy { it.cellKey })
        return items to (rows.size >= MAX_CELLS)
    }

    private fun List<CellHistoryItem>.inWindow(sinceMs: Long?): List<CellHistoryItem> =
        if (sinceMs == null) this else filter { it.lastSeenMs >= sinceMs }

    private fun newSince(sinceMs: Long?): Long = sinceMs ?: (nowMs() - DEFAULT_NEW_WINDOW_MS)

    private fun CellHistoryItem.isNew(newSince: Long) = firstSeenMs >= newSince

    private fun CellHistoryItem.isAlert() = incidentCount > 0

    companion object {
        /** The most cells that one snapshot reads. */
        const val MAX_CELLS: Int = 10_000

        const val DEFAULT_PAGE_SIZE: Int = 50
        const val MAX_PAGE_SIZE: Int = 500

        /** "New" without a window: first seen in the last seven days. */
        const val DEFAULT_NEW_WINDOW_MS: Long = 7L * 24 * 60 * 60 * 1000

        private const val MAX_MCC_MNC = 999

        /**
         * The item of [row]. A row with a blank cell key gives null. Values that are not valid
         * become null, and negative counts become 0.
         */
        internal fun toItem(row: CellRow): CellHistoryItem? {
            if (row.cellKey.isBlank()) return null
            val mcc = row.mcc?.takeIf { it in 0..MAX_MCC_MNC }
            val mnc = row.mnc?.takeIf { it in 0..MAX_MCC_MNC }
            return CellHistoryItem(
                cellKey = row.cellKey,
                netType = row.netType,
                plmn = if (mcc != null && mnc != null) Plmn(mcc, mnc) else null,
                areaCode = row.tacLac?.takeIf { it >= 0 },
                cellId = row.cid?.takeIf { it >= 0 },
                pci = row.pci?.takeIf { it >= 0 },
                arfcn = row.arfcn?.takeIf { it >= 0 },
                band = row.band?.takeIf { it.isNotBlank() },
                firstSeenMs = minOf(row.firstSeenMs, row.lastSeenMs),
                lastSeenMs = maxOf(row.firstSeenMs, row.lastSeenMs),
                location = location(row.approxLat, row.approxLon, row.approxAccM),
                incidentCount = row.incidentCount.coerceAtLeast(0),
            )
        }

        private fun location(lat: Double?, lon: Double?, accuracyM: Double?): ApproxLocation? {
            if (lat == null || lon == null) return null
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
            val accuracy = accuracyM?.takeIf { it.isFinite() && it >= 0.0 }
            return ApproxLocation(lat, lon, accuracy)
        }
    }
}
