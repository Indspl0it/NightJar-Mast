package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * Writes one `downloads` row per request to the database.
 *
 * The request auditor runs inside OkHttp, on a network thread, and cannot suspend. So it only puts
 * the row in a short in-memory queue ([writeSent], [writeBlocked]), and the suspend caller of the
 * request writes the queue to the database with [flush], after the response body is closed. No
 * database call blocks a network thread, and no `runBlocking` is used.
 *
 * Durability: [flush] returns after the database has committed each row it took. A row that is still
 * in the queue when the process is killed is lost; the caller flushes after each request, so that
 * is at most the rows of the request in flight. The auditor queues a blocked row before the request
 * fails, and a sent row when the response body is finished.
 *
 * Bounds: the database deletes rows older than its retention window for `downloads`. Each row has
 * length-limited columns. The queue holds at most [maxPending] rows; a row that does not fit is
 * counted in [droppedRows]. Blocked rows are also limited to [blockedRowsPerHour] per hour, because
 * a broken caller can repeat a blocked request in a loop. Rows for sent requests are never dropped
 * by that limit.
 *
 * A row that cannot be written (database error, timeout) or that is over a limit is counted in
 * [droppedRows]. A failed write never changes what happens to the request.
 */
public class RequestLog(
    private val dao: DownloadLogDao,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    private val blockedRowsPerHour: Int = DEFAULT_BLOCKED_ROWS_PER_HOUR,
    private val monoNanos: () -> Long = System::nanoTime,
    private val maxPending: Int = DEFAULT_MAX_PENDING,
) {
    init {
        require(writeTimeoutMs > 0) { "writeTimeoutMs must be positive" }
        require(blockedRowsPerHour >= 0) { "blockedRowsPerHour must not be negative" }
        require(maxPending > 0) { "maxPending must be positive" }
    }

    private val dropped = AtomicLong(0)
    private val budgetLock = Any()
    private var windowStartNanos: Long? = null
    private var blockedInWindow: Int = 0

    private val queueLock = Any()
    private val pending = ArrayDeque<DownloadRow>()

    /** Rows not written since this log was made: failed writes plus rows over a limit. */
    public val droppedRows: Long get() = dropped.get()

    /** The number of rows that wait for [flush]. */
    public val pendingRows: Int get() = synchronized(queueLock) { pending.size }

    /** Queues the row of a sent request. True when the row was queued. */
    internal fun writeSent(row: DownloadRow): Boolean = enqueue(row)

    /** Queues the row of a blocked request, inside the hourly limit. True when the row was queued. */
    internal fun writeBlocked(row: DownloadRow): Boolean {
        if (!takeBlockedBudget()) {
            dropped.incrementAndGet()
            return false
        }
        return enqueue(row)
    }

    /**
     * Writes the queued rows to the database, oldest first, and returns how many the database
     * committed. A cancel puts the row in hand back in front of the queue and rethrows, so no row is
     * lost by a cancel. Call it after the response of a request is closed.
     */
    public suspend fun flush(): Int {
        var written = 0
        while (true) {
            val row = synchronized(queueLock) { pending.removeFirstOrNull() } ?: return written
            try {
                withTimeout(writeTimeoutMs) { dao.insert(row) }
                written++
            } catch (e: TimeoutCancellationException) {
                dropped.incrementAndGet()
            } catch (e: CancellationException) {
                synchronized(queueLock) { pending.addFirst(row) }
                throw e
            } catch (e: Exception) {
                // Database errors (disk full, closed, locked) never change what happens to the request.
                dropped.incrementAndGet()
            }
        }
    }

    private fun enqueue(row: DownloadRow): Boolean {
        val queued = synchronized(queueLock) {
            if (pending.size >= maxPending) {
                false
            } else {
                pending.addLast(row)
                true
            }
        }
        if (!queued) dropped.incrementAndGet()
        return queued
    }

    private fun takeBlockedBudget(): Boolean = synchronized(budgetLock) {
        val now = monoNanos()
        val start = windowStartNanos
        if (start == null || now - start >= BUDGET_WINDOW_NANOS || now < start) {
            windowStartNanos = now
            blockedInWindow = 0
        }
        if (blockedInWindow >= blockedRowsPerHour) {
            false
        } else {
            blockedInWindow++
            true
        }
    }

    public companion object {
        public const val DEFAULT_WRITE_TIMEOUT_MS: Long = 5_000
        public const val DEFAULT_BLOCKED_ROWS_PER_HOUR: Int = 1_000
        public const val DEFAULT_MAX_PENDING: Int = 256
        public const val BUDGET_WINDOW_MS: Long = 3_600_000
        private const val BUDGET_WINDOW_NANOS: Long = BUDGET_WINDOW_MS * 1_000_000L
    }
}
