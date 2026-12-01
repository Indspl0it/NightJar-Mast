package dev.nightjar.mast.downloader.report

import androidx.paging.PagingSource
import androidx.paging.PagingState
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlin.coroutines.cancellation.CancellationException

/**
 * Pages the `downloads` rows, newest first, by time windows.
 *
 * The key is a time in epoch milliseconds:
 * - Refresh and append: the exclusive upper bound. The page holds the newest rows before it.
 * - Prepend: the inclusive lower bound. The page holds the oldest rows from it on.
 * A null refresh key starts at the top, rows with a time after now (from a clock change) included.
 *
 * A window starts at one day. An empty window doubles, so a log with long quiet spans needs few
 * reads. A window with more than [maxPageRows] rows halves, down to one minute. One load makes at
 * most [maxQueries] reads. When the budget ends on an empty window, the page is empty and the next
 * load goes on from where this one stopped, so the paging always moves forward.
 *
 * The source reads a snapshot. The repository invalidates it when the log changes.
 *
 * @param nowMs the wall clock, read once for each top load.
 */
internal class DownloadLogPagingSource(
    private val dao: DownloadLogDao,
    private val nowMs: () -> Long,
    private val maxPageRows: Int = DEFAULT_MAX_PAGE_ROWS,
    private val maxQueries: Int = DEFAULT_MAX_QUERIES,
) : PagingSource<Long, DownloadRow>() {

    init {
        require(maxPageRows > 0) { "A page needs room for at least one row: $maxPageRows" }
        require(maxQueries > 0) { "A load needs at least one read: $maxQueries" }
    }

    /**
     * The key and the window size where the last load stopped on its read budget, for each
     * direction. Paging loads one direction at a time, so one entry each is enough.
     */
    @Volatile
    private var olderHint: Pair<Long, Long>? = null

    @Volatile
    private var newerHint: Pair<Long, Long>? = null

    /** One read window `[lo, hi)` and its rows, oldest first. */
    private class Window(val lo: Long, val hi: Long, val rows: List<DownloadRow>)

    override suspend fun load(params: LoadParams<Long>): LoadResult<Long, DownloadRow> = try {
        val window = when (params) {
            is LoadParams.Prepend -> newer(params.key)
            is LoadParams.Append -> older(params.key)
            is LoadParams.Refresh -> older(params.key ?: Long.MAX_VALUE)
        }
        LoadResult.Page(
            data = window.rows.asReversed(),
            prevKey = if (window.hi == Long.MAX_VALUE) null else window.hi,
            nextKey = if (window.lo == Long.MIN_VALUE) null else window.lo,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        LoadResult.Error(e)
    }

    /**
     * The key that keeps the row at the anchor in view after an invalidation: just above its time,
     * so the refresh page starts with it and newer rows come by prepend.
     */
    override fun getRefreshKey(state: PagingState<Long, DownloadRow>): Long? {
        val anchor = state.anchorPosition ?: return null
        val row = state.closestItemToPosition(anchor) ?: return null
        return saturatingAdd(row.tsMs, 1).takeIf { it != Long.MAX_VALUE }
    }

    /** The newest rows before [hi]. At the top ([Long.MAX_VALUE]) the first window ends now. */
    private suspend fun older(hi: Long): Window {
        val base = if (hi == Long.MAX_VALUE) nowMs() else hi
        var span = olderHint?.takeIf { it.first == hi }?.second ?: DAY_MS
        var shrinking = false
        var last = Window(hi, hi, emptyList())
        repeat(maxQueries) {
            val lo = saturatingSub(base, span)
            val rows = dao.between(lo, hi)
            last = Window(lo, hi, rows)
            when {
                rows.size > maxPageRows && span > MIN_SPAN_MS -> {
                    shrinking = true
                    span = (span / 2).coerceAtLeast(MIN_SPAN_MS)
                }

                rows.isNotEmpty() || lo == Long.MIN_VALUE || shrinking -> return last

                else -> span = saturatingAdd(span, span)
            }
        }
        // The budget ended on empty windows: the next load goes on with the grown window.
        olderHint = if (last.rows.isEmpty() && !shrinking) last.lo to span else null
        return last
    }

    /** The oldest rows from [lo] on. The top window ends at [Long.MAX_VALUE]. */
    private suspend fun newer(lo: Long): Window {
        var span = newerHint?.takeIf { it.first == lo }?.second ?: DAY_MS
        var shrinking = false
        var last = Window(lo, lo, emptyList())
        repeat(maxQueries) {
            val hi = saturatingAdd(lo, span)
            val rows = dao.between(lo, hi)
            last = Window(lo, hi, rows)
            when {
                rows.size > maxPageRows && span > MIN_SPAN_MS -> {
                    shrinking = true
                    span = (span / 2).coerceAtLeast(MIN_SPAN_MS)
                }

                rows.isNotEmpty() || hi == Long.MAX_VALUE || shrinking -> return last

                else -> span = saturatingAdd(span, span)
            }
        }
        newerHint = if (last.rows.isEmpty() && !shrinking) last.hi to span else null
        return last
    }

    companion object {
        /** A window with more rows than this halves. */
        const val DEFAULT_MAX_PAGE_ROWS: Int = 500

        /** The most reads of one load. */
        const val DEFAULT_MAX_QUERIES: Int = 64

        /** The shortest window. */
        const val MIN_SPAN_MS: Long = 60_000L
    }
}
