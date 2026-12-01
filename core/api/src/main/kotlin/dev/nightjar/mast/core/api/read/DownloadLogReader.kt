package dev.nightjar.mast.core.api.read

import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import kotlinx.coroutines.flow.Flow

/**
 * Reads the download log, so that the user can check every request that the app made or blocked.
 *
 * Each function emits the current value first, then a new value each time the log changes.
 *
 * @since apiLevel 1
 */
public interface DownloadLogReader {
    /**
     * Emits the newest entries, newest first, at most [limit] of them (capped by
     * [ReadLimits.items]).
     *
     * @throws IllegalArgumentException when [limit] is less than 1.
     * @since apiLevel 1
     */
    public fun recent(limit: Int): Flow<List<DownloadLogEntry>>

    /**
     * Emits the entries of one download job, oldest first, at most [ReadLimits.MAX_ITEMS] of them
     * (the newest, so a long retry series still shows its latest requests). Emits an empty list
     * when the job is not known.
     *
     * @since apiLevel 1
     */
    public fun job(jobId: String): Flow<List<DownloadLogEntry>>

    /**
     * Emits the totals of all requests that started in [span]. The totals count every request,
     * with no item cap.
     *
     * @since apiLevel 1
     */
    public fun totals(span: TimeSpan): Flow<DownloadTotals>
}

/**
 * The totals of a set of download requests.
 *
 * @property requests The number of requests, including blocked requests.
 * @property blocked The number of requests that the downloader blocked.
 * @property bytesIn The number of bytes received.
 * @property bytesOut The number of bytes sent.
 * @since apiLevel 1
 */
public data class DownloadTotals(
    public val requests: Int,
    public val blocked: Int,
    public val bytesIn: Long,
    public val bytesOut: Long,
) {
    init {
        require(requests >= 0 && blocked >= 0) { "Counts cannot be negative." }
        require(blocked <= requests) { "Blocked requests ($blocked) are part of all requests ($requests)." }
        require(bytesIn >= 0 && bytesOut >= 0) { "Byte counts cannot be negative." }
    }

    /**
     * Shared totals values.
     *
     * @since apiLevel 1
     */
    public companion object {
        /**
         * The totals with no requests.
         *
         * @since apiLevel 1
         */
        public val EMPTY: DownloadTotals = DownloadTotals(requests = 0, blocked = 0, bytesIn = 0, bytesOut = 0)
    }
}
