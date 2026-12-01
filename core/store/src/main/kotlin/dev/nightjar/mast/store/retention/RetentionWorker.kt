package dev.nightjar.mast.store.retention

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.nightjar.mast.store.api.RetentionRule
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs the retention executor once a day.
 *
 * Results:
 * - A completed run, or a run that found another run in progress, is a success.
 * - A run with an invalid wall clock, a failed run or an error fails for this period. There is no
 *   retry and no backoff: the next period runs as usual. Nothing was deleted on an invalid clock,
 *   and every committed batch of a failed run stays counted, so the next run deletes only what is
 *   still due.
 * - When the system stops the worker, the cancellation goes up unchanged. The executor is crash safe,
 *   so the next run continues.
 *
 * The output data holds the outcome and the counts of the run, for the Health screen and the logs.
 */
@HiltWorker
class RetentionWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val executor: RetentionExecutor,
    private val rules: Set<@JvmSuppressWildcards RetentionRule>,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val report = try {
            executor.run(rules)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(errorData(e))
        }
        val output = outputOf(report)
        return when (report.outcome) {
            RetentionOutcome.COMPLETED, RetentionOutcome.ALREADY_RUNNING -> Result.success(output)
            RetentionOutcome.CLOCK_INVALID, RetentionOutcome.FAILED -> Result.failure(output)
        }
    }

    companion object {
        /** The unique name of the daily work. */
        const val WORK_NAME: String = "nightjar-retention-daily"

        /** Output key: the [RetentionOutcome] name, or [OUTCOME_ERROR] when the run threw. */
        const val KEY_OUTCOME: String = "outcome"

        /** Output key: rows deleted by the run. */
        const val KEY_DELETED_ROWS: String = "deleted_rows"

        /** Output key: bytes freed by the run. */
        const val KEY_FREED_BYTES: String = "freed_bytes"

        /** Output key: capture files that could not be deleted yet. */
        const val KEY_FILE_DELETE_FAILURES: String = "file_delete_failures"

        /** Output key: the error message, cut to [MAX_ERROR_CHARS] characters. */
        const val KEY_ERROR: String = "error"

        /** The [KEY_OUTCOME] value when the run threw. */
        const val OUTCOME_ERROR: String = "ERROR"

        internal const val PERIOD_HOURS: Long = 24
        internal const val MAX_ERROR_CHARS: Int = 200

        /**
         * Queues the daily run. A run that is queued already stays, so this is safe at each app start.
         *
         * The only condition is a battery that is not low. There is no storage condition: a run frees
         * storage, so it must also run when storage is low.
         */
        fun schedule(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<RetentionWorker>(PERIOD_HOURS, TimeUnit.HOURS)
                .setConstraints(constraints())
                .build()
            workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        internal fun constraints(): Constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()

        internal fun outputOf(report: RetentionReport): Data = workDataOf(
            KEY_OUTCOME to report.outcome.name,
            KEY_DELETED_ROWS to report.deletedRows,
            KEY_FREED_BYTES to report.freedBytes,
            KEY_FILE_DELETE_FAILURES to report.fileDeleteFailures,
            KEY_ERROR to report.error?.take(MAX_ERROR_CHARS),
        )

        private fun errorData(e: Exception): Data = workDataOf(
            KEY_OUTCOME to OUTCOME_ERROR,
            KEY_ERROR to (e.message ?: e.javaClass.simpleName).take(MAX_ERROR_CHARS),
        )
    }
}
