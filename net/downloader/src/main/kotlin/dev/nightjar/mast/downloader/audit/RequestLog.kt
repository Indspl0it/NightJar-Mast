package dev.nightjar.mast.downloader.audit

import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes one `downloads` row per request to the database.
 *
 * Durability: a write returns only after the database has committed the row, so the row survives
 * a process kill. After a power loss it is kept when the database has synced it (SQLite WAL
 * behaviour). The auditor writes a blocked row before the request fails, and a sent row when the
 * response body is finished.
 *
 * Bounds: the database deletes rows older than its retention window for `downloads`. Each row has
 * length-limited columns. Blocked rows are also limited to [blockedRowsPerHour] per hour, because
 * a broken caller can repeat a blocked request in a loop. Rows for sent requests are never dropped
 * by that limit; the number of sent requests is limited by the job sizes.
 *
 * A row that cannot be written (database error, timeout, interrupt) or that is over the blocked-row
 * limit is counted in [droppedRows]. A failed write never changes what happens to the request.
 *
 * The writes block the calling thread for up to [writeTimeoutMs] (5 s by default). A blocked row is
 * written on the thread that runs the call. A sent row is written inside the response body `read()`
 * or `close()` call. So never execute a downloader call, or read or close its response body, on
 * the main thread.
 */
public class RequestLog(
    private val dao: DownloadLogDao,
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    private val blockedRowsPerHour: Int = DEFAULT_BLOCKED_ROWS_PER_HOUR,
    private val monoNanos: () -> Long = System::nanoTime,
) {
    init {
        require(writeTimeoutMs > 0) { "writeTimeoutMs must be positive" }
        require(blockedRowsPerHour >= 0) { "blockedRowsPerHour must not be negative" }
    }

    private val dropped = AtomicLong(0)
    private val budgetLock = Any()
    private var windowStartNanos: Long? = null
    private var blockedInWindow: Int = 0

    /** Rows not written since this log was made: failed writes plus blocked rows over the hourly limit. */
    public val droppedRows: Long get() = dropped.get()

    /** Writes the row of a sent request. True when the database committed it. */
    internal fun writeSent(row: DownloadRow): Boolean = insert(row)

    /** Writes the row of a blocked request, inside the hourly limit. True when the database committed it. */
    internal fun writeBlocked(row: DownloadRow): Boolean {
        if (!takeBlockedBudget()) {
            dropped.incrementAndGet()
            return false
        }
        return insert(row)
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

    private fun insert(row: DownloadRow): Boolean {
        val ok = try {
            runBlocking { withTimeout(writeTimeoutMs) { dao.insert(row) } }
            true
        } catch (e: TimeoutCancellationException) {
            false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (e: Exception) {
            // Database errors (disk full, closed, locked) never change what happens to the request.
            false
        }
        if (!ok) dropped.incrementAndGet()
        return ok
    }

    public companion object {
        public const val DEFAULT_WRITE_TIMEOUT_MS: Long = 5_000
        public const val DEFAULT_BLOCKED_ROWS_PER_HOUR: Int = 1_000
        public const val BUDGET_WINDOW_MS: Long = 3_600_000
        private const val BUDGET_WINDOW_NANOS: Long = BUDGET_WINDOW_MS * 1_000_000L
    }
}
