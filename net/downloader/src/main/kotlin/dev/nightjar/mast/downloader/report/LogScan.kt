package dev.nightjar.mast.downloader.report

import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow

/** One day, in milliseconds. */
internal const val DAY_MS: Long = 24L * 60 * 60 * 1_000

/** The window of the per-purpose totals. */
internal const val TOTALS_DAYS: Int = 30

/** The request method that the downloader uses. Every other method is an upload risk. */
internal const val METHOD_GET: String = "GET"

/** [a] + [b], held at the [Long] limits instead of an overflow. */
internal fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    // An overflow happens only when both have the same sign and the sum has the other sign.
    return if (((a xor sum) and (b xor sum)) < 0) {
        if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        sum
    }
}

/** [a] - [b], held at the [Long] limits instead of an overflow. */
internal fun saturatingSub(a: Long, b: Long): Long =
    if (b == Long.MIN_VALUE) saturatingAdd(saturatingAdd(a, Long.MAX_VALUE), 1) else saturatingAdd(a, -b)

/**
 * The totals of the requests of one purpose.
 *
 * @property requests the number of requests, blocked requests included.
 * @property bytesIn the number of bytes received.
 * @property bytesOut the number of request body bytes sent. The downloader always sends 0.
 * @property blocked the number of requests that the downloader blocked before sending.
 */
public data class PurposeTotals(val requests: Int, val bytesIn: Long, val bytesOut: Long, val blocked: Int) {
    init {
        require(requests >= 0 && blocked >= 0) { "Counts cannot be negative." }
        require(blocked <= requests) { "Blocked requests ($blocked) are part of all requests ($requests)." }
        require(bytesIn >= 0 && bytesOut >= 0) { "Byte counts cannot be negative." }
    }

    /** These totals with [row] added. At [Int.MAX_VALUE] requests the counts stop. */
    internal fun plus(row: DownloadRow): PurposeTotals {
        if (requests == Int.MAX_VALUE) return this
        return PurposeTotals(
            requests = requests + 1,
            bytesIn = saturatingAdd(bytesIn, row.bytesIn.coerceAtLeast(0)),
            bytesOut = saturatingAdd(bytesOut, row.bytesOut.coerceAtLeast(0)),
            blocked = if (row.blockedReason != null) blocked + 1 else blocked,
        )
    }

    public companion object {
        /** The totals with no requests. */
        public val EMPTY: PurposeTotals = PurposeTotals(requests = 0, bytesIn = 0, bytesOut = 0, blocked = 0)
    }
}

/**
 * The result of one pass over the whole download log.
 *
 * @property totals the per-purpose totals of the requests of the last 30 days (and of requests
 *   with a time after now, from a clock change), by purpose.
 * @property requests the number of requests in the whole log.
 * @property bytesOut the request body bytes of the whole log.
 * @property sentNonGet the number of sent requests of the whole log with a method other than GET.
 *   A blocked request was never sent, so it does not count.
 * @property atMs the time of the pass.
 * @property oldestTotalMs the time of the oldest request that is inside the totals window, or null
 *   when there is none. The totals change when that request leaves the window.
 */
internal data class LogScan(
    val totals: Map<String, PurposeTotals>,
    val requests: Long,
    val bytesOut: Long,
    val sentNonGet: Long,
    val atMs: Long,
    val oldestTotalMs: Long? = null,
) {
    /** True when the log proves that nothing was uploaded. */
    val nothingUploaded: Boolean
        get() = bytesOut == 0L && sentNonGet == 0L
}

/**
 * Reads the whole download log once, a time window at a time, so that memory holds at most one
 * window of rows. Windows, newest first:
 * - from now on (rows from a clock change),
 * - one window for each of the last 30 days,
 * - one window for each week of the year before,
 * - one window for everything older (the retention job normally leaves nothing there).
 */
internal suspend fun scanLog(dao: DownloadLogDao, nowMs: Long): LogScan {
    val totalsFrom = saturatingSub(nowMs, TOTALS_DAYS * DAY_MS)
    val totals = HashMap<String, PurposeTotals>()
    var requests = 0L
    var bytesOut = 0L
    var sentNonGet = 0L
    var oldestTotalMs: Long? = null
    for ((from, to) in scanWindows(nowMs)) {
        for (row in dao.between(from, to)) {
            requests = saturatingAdd(requests, 1)
            bytesOut = saturatingAdd(bytesOut, row.bytesOut.coerceAtLeast(0))
            if (row.blockedReason == null && row.method != METHOD_GET) {
                sentNonGet = saturatingAdd(sentNonGet, 1)
            }
            if (row.tsMs >= totalsFrom) {
                oldestTotalMs = minOf(oldestTotalMs ?: row.tsMs, row.tsMs)
                totals[row.purpose] = (totals[row.purpose] ?: PurposeTotals.EMPTY).plus(row)
            }
        }
    }
    return LogScan(totals, requests, bytesOut, sentNonGet, nowMs, oldestTotalMs)
}

/** The windows of [scanLog], each one `[from, to)`, newest first, with no gap and no overlap. */
internal fun scanWindows(nowMs: Long): List<Pair<Long, Long>> {
    val windows = ArrayList<Pair<Long, Long>>(1 + TOTALS_DAYS + WEEKS_BEFORE + 1)
    if (nowMs < Long.MAX_VALUE) windows += nowMs to Long.MAX_VALUE
    var upper = nowMs
    repeat(TOTALS_DAYS) {
        val lower = saturatingSub(upper, DAY_MS)
        if (lower < upper) windows += lower to upper
        upper = lower
    }
    repeat(WEEKS_BEFORE) {
        val lower = saturatingSub(upper, WEEK_MS)
        if (lower < upper) windows += lower to upper
        upper = lower
    }
    if (Long.MIN_VALUE < upper) windows += Long.MIN_VALUE to upper
    return windows
}

private const val WEEK_MS: Long = 7 * DAY_MS
private const val WEEKS_BEFORE: Int = 52
