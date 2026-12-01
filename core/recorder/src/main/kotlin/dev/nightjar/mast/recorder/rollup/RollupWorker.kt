package dev.nightjar.mast.recorder.rollup

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs the minute rollup every hour ([RollupRunner.runOnce]), once its window has settled.
 *
 * The work needs no network and no charger. It waits only while the battery is low: the rollup
 * is not urgent, because the raw rows stay for days and the readers also read them. It reads and
 * writes only the local store. A failed run ends the period with a failure and has no retry or
 * backoff: the windows it finished stay finished, and the next period continues from the cursor.
 * When the system stops the worker, the cancellation goes up unchanged.
 */
@HiltWorker
class RollupWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val runner: RollupRunner,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = when (RollupWork.run(runner)) {
        RollupWork.Outcome.SUCCESS -> Result.success()
        RollupWork.Outcome.FAILURE -> Result.failure()
    }

    companion object {
        /** The unique name of the periodic work. */
        const val WORK_NAME: String = "nightjar-recorder-rollup"

        /** The period of the work. One run rolls up one hour window, so a longer period needs fewer wake-ups. */
        const val PERIOD_MINUTES: Long = 60

        /**
         * Queues the periodic rollup. Work that is queued already is updated in place (UPDATE), so a
         * call at each start never adds a second copy, and an app update that changes the period or the
         * conditions reaches the work that an older version queued.
         */
        fun schedule(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<RollupWorker>(PERIOD_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .build()
            workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}

/** The decision of one rollup run, without Android types, so a plain unit test can check it. */
object RollupWork {
    /** What the worker reports. */
    enum class Outcome { SUCCESS, FAILURE }

    /**
     * Runs [runner] once. A run that throws fails the period; the next period runs again from the
     * cursor. Cancellation is never caught.
     */
    suspend fun run(runner: RollupRunner): Outcome = try {
        runner.runOnce()
        Outcome.SUCCESS
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Outcome.FAILURE
    }
}
