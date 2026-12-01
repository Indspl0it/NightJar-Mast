package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.core.api.read.DownloadTotals
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The download log of the Settings screen, read from the `downloads` table that the downloader
 * writes for every request it makes or blocks.
 *
 * - [recent] follows the newest rows.
 * - [job] and [totals] read the rows again each time the table changes. The downloader keeps the
 *   table short (old rows are purged), so a full read stays small.
 * - A row that is not a valid entry (an empty host, a negative byte count) is left out, so one bad
 *   row never hides the log.
 */
class StoreDownloadLogReader(private val dao: DownloadLogDao) : DownloadLogReader {

    /** @throws IllegalArgumentException when [limit] is less than 1. */
    override fun recent(limit: Int): Flow<List<DownloadLogEntry>> {
        val capped = ReadLimits.items(limit)
        return dao.observeRecent(capped).map { rows -> rows.mapNotNull(::entryOf) }
    }

    override fun job(jobId: String): Flow<List<DownloadLogEntry>> = changes()
        .map {
            dao.between(0L, Long.MAX_VALUE)
                .filter { it.jobId == jobId }
                .takeLast(ReadLimits.MAX_ITEMS)
                .mapNotNull(::entryOf)
        }
        .distinctUntilChanged()

    override fun totals(span: TimeSpan): Flow<DownloadTotals> = changes()
        .map { totalsOf(dao.between(span.startMs, span.endMs)) }
        .distinctUntilChanged()

    /** Emits once at the start and again after each change of the table. */
    private fun changes(): Flow<Unit> = dao.observeRecent(1).map { }.conflate()

    internal companion object {
        /** The entry of [row], or null when the row is not a valid entry. */
        fun entryOf(row: DownloadRow): DownloadLogEntry? = try {
            DownloadLogEntry(
                id = row.id,
                tsMs = row.tsMs,
                jobId = row.jobId,
                purpose = row.purpose,
                host = row.host,
                path = row.path,
                method = row.method,
                bytesIn = row.bytesIn,
                bytesOut = row.bytesOut,
                status = row.status,
                durationMs = row.durationMs,
                regionBox = row.regionBox,
                blockedReason = row.blockedReason,
            )
        } catch (_: IllegalArgumentException) {
            null
        }

        /** The totals of [rows]. A negative byte count adds nothing; the sums stop at the largest value. */
        fun totalsOf(rows: List<DownloadRow>): DownloadTotals {
            var bytesIn = 0L
            var bytesOut = 0L
            var blocked = 0
            for (row in rows) {
                bytesIn = saturatingAdd(bytesIn, row.bytesIn.coerceAtLeast(0L))
                bytesOut = saturatingAdd(bytesOut, row.bytesOut.coerceAtLeast(0L))
                if (row.blockedReason != null) blocked++
            }
            return DownloadTotals(requests = rows.size, blocked = blocked, bytesIn = bytesIn, bytesOut = bytesOut)
        }

        private fun saturatingAdd(a: Long, b: Long): Long = if (b > Long.MAX_VALUE - a) Long.MAX_VALUE else a + b
    }
}
