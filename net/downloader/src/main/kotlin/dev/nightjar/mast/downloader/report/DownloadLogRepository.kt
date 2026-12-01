package dev.nightjar.mast.downloader.report

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.insertSeparators
import androidx.paging.map
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/** One item of the download log list. */
sealed interface DownloadLogItem {
    /** A stable key for the list. */
    val key: String

    /**
     * The start of a run of rows of one job. Rows of two jobs that ran at the same time can give
     * more than one header for a job.
     *
     * @property newestTsMs the time of the newest row of the run.
     */
    data class JobHeader(val jobId: String, val purpose: String, val newestTsMs: Long, val firstRowId: Long) :
        DownloadLogItem {
        override val key: String get() = "job:$firstRowId"
    }

    /** One request. */
    data class Request(val row: DownloadRow) : DownloadLogItem {
        override val key: String get() = "row:${row.id}"
    }
}

/**
 * Reads the download log for the "Your data" screen. Everything comes from the local database,
 * so it works with no network.
 *
 * Changes of the log reach the readers as they happen, conflated: while a reader is busy with one
 * read, any number of changes give one more read. The totals are worked out from the clock at each
 * read, so the 30-day window is right whenever the screen is shown. There is no timer and no
 * periodic read.
 *
 * @param nowMs the wall clock.
 */
class DownloadLogRepository(
    private val dao: DownloadLogDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /**
     * The `downloads` rows, newest first, with a [DownloadLogItem.JobHeader] before each run of
     * rows of one job. A change of the log invalidates the list, which keeps the row in view.
     */
    fun log(pageSize: Int = DEFAULT_PAGE_SIZE): Flow<PagingData<DownloadLogItem>> {
        require(pageSize > 0) { "A page needs at least one row: $pageSize" }
        return channelFlow {
            val current = AtomicReference<DownloadLogPagingSource?>(null)
            val pager = Pager(PagingConfig(pageSize = pageSize, enablePlaceholders = false)) {
                DownloadLogPagingSource(dao, nowMs).also { current.set(it) }
            }
            launch { changes().collect { current.get()?.invalidate() } }
            pager.flow.map { it.withJobHeaders() }.collect { send(it) }
        }
    }

    /**
     * The per-purpose totals of the last 30 days: requests, bytes received, bytes sent (always 0)
     * and blocked requests. Null while the log is not read yet or when it cannot be read: a
     * total that is not known never reads as zero.
     */
    fun totals(): Flow<Map<String, PurposeTotals>?> = scans().map { it?.totals }

    /** One pass over the whole log after each change, or null when the log cannot be read. */
    internal fun scans(): Flow<LogScan?> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch { changes().collect { wake.trySend(Unit) } }
        while (true) {
            val scan = scanOrNull()
            send(scan)
            // Wait for a change of the log. A request that leaves the window is dropped at the next read.
            wake.receive()
        }
    }.conflate()

    private suspend fun scanOrNull(): LogScan? = try {
        scanLog(dao, nowMs())
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        null
    }

    /**
     * One value after each change of the log, the first one not included. Conflated: the latest
     * change is never lost, and changes that come during one read give one more value.
     */
    private fun changes(): Flow<Unit> = dao.observeRecent(1)
        .drop(1)
        .conflate()
        .map { }

    companion object {
        /** The default page size of the log list. */
        const val DEFAULT_PAGE_SIZE: Int = 50
    }
}

/** These rows as list items, with a job header before each run of rows of one job. */
internal fun PagingData<DownloadRow>.withJobHeaders(): PagingData<DownloadLogItem> = map { DownloadLogItem.Request(it) }
    .insertSeparators<DownloadLogItem.Request, DownloadLogItem> { before, after ->
        jobHeaderBetween(before?.row, after?.row)
    }

/** The job header between [before] and [after] in the newest-first list, or null when none goes there. */
internal fun jobHeaderBetween(before: DownloadRow?, after: DownloadRow?): DownloadLogItem.JobHeader? {
    if (after == null) return null
    if (before != null && before.jobId == after.jobId) return null
    return DownloadLogItem.JobHeader(
        jobId = after.jobId,
        purpose = after.purpose,
        newestTsMs = after.tsMs,
        firstRowId = after.id,
    )
}
