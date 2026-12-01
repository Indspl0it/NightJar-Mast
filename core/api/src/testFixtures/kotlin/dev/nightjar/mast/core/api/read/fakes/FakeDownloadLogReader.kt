package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.core.api.read.DownloadTotals
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [DownloadLogReader].
 *
 * The order of entries is the request start time, then the entry ID, so the order is stable when
 * two requests start in the same millisecond. [totals] counts every entry in the span, with no item
 * cap. Counts and byte sums stop at the largest value instead of wrapping. A bad limit throws at
 * the call, before a flow exists.
 */
public class FakeDownloadLogReader(
    entries: List<DownloadLogEntry> = emptyList(),
) : DownloadLogReader {
    private val state = MutableStateFlow(entries.toList())

    override fun recent(limit: Int): Flow<List<DownloadLogEntry>> {
        val count = ReadLimits.items(limit)
        return state.map { it.sortedWith(ORDER.reversed()).take(count) }.distinctUntilChanged()
    }

    override fun job(jobId: String): Flow<List<DownloadLogEntry>> =
        state.map { all ->
            all.filter { it.jobId == jobId }.sortedWith(ORDER).takeLast(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()

    override fun totals(span: TimeSpan): Flow<DownloadTotals> =
        state.map { all -> totalsOf(all.filter { it.tsMs in span }) }.distinctUntilChanged()

    /** Adds one entry to the log. */
    public fun add(entry: DownloadLogEntry) {
        state.update { it + entry }
    }

    /** Removes all entries. */
    public fun clear() {
        state.value = emptyList()
    }

    public companion object {
        /** A reader seeded with the design download log: map tiles, a data update and one blocked request. */
        public fun seeded(): FakeDownloadLogReader = FakeDownloadLogReader(DesignSeed.downloads())

        private val ORDER: Comparator<DownloadLogEntry> =
            compareBy<DownloadLogEntry> { it.tsMs }.thenBy { it.id }

        private fun totalsOf(entries: List<DownloadLogEntry>): DownloadTotals {
            if (entries.isEmpty()) return DownloadTotals.EMPTY
            var requests = 0L
            var blocked = 0L
            var bytesIn = 0L
            var bytesOut = 0L
            for (entry in entries) {
                requests++
                if (entry.blocked) blocked++
                bytesIn = saturatingAdd(bytesIn, entry.bytesIn)
                bytesOut = saturatingAdd(bytesOut, entry.bytesOut)
            }
            return DownloadTotals(
                requests = requests.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                blocked = blocked.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                bytesIn = bytesIn,
                bytesOut = bytesOut,
            )
        }
    }
}
