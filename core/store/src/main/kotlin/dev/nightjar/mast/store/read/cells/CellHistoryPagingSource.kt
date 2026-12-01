package dev.nightjar.mast.store.read.cells

import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A paging source over one snapshot of cells. The key is the index of the first item of a page
 * (for an append or a refresh) or the index after the last item (for a prepend).
 *
 * The first load reads the snapshot with [read]. Later loads page through the same snapshot, so
 * the pages of one generation always agree. A read error gives [PagingSource.LoadResult.Error],
 * and the next load tries again.
 */
internal class CellHistoryPagingSource(
    private val read: suspend () -> List<CellHistoryItem>,
) : PagingSource<Int, CellHistoryItem>() {

    private val lock = Mutex()
    private var snapshot: List<CellHistoryItem>? = null

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, CellHistoryItem> {
        val items = try {
            items()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            return LoadResult.Error(e)
        }
        val size = items.size
        val key = (params.key ?: 0).coerceIn(0, size)
        val loadSize = params.loadSize.coerceAtLeast(1)
        val from: Int
        val to: Int
        if (params is LoadParams.Prepend) {
            from = (key - loadSize).coerceAtLeast(0)
            to = key
        } else {
            from = key
            to = if (loadSize >= size - key) size else key + loadSize
        }
        return LoadResult.Page(
            data = items.subList(from, to).toList(),
            prevKey = if (from == 0) null else from,
            nextKey = if (to >= size) null else to,
        )
    }

    /** Starts a refresh near the item the user looked at last. */
    override fun getRefreshKey(state: PagingState<Int, CellHistoryItem>): Int? {
        val anchor = state.anchorPosition ?: return null
        return (anchor - state.config.initialLoadSize / 2).coerceAtLeast(0)
    }

    private suspend fun items(): List<CellHistoryItem> = lock.withLock {
        snapshot ?: read().also { snapshot = it }
    }
}
