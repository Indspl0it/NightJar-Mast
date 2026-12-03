package dev.nightjar.mast.downloader.regions

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs the region downloads. There is no retry and no backoff: a run that ends early returns
 * `failure()`, the rows stay pending, and the next event queues the work again (a position in a new
 * region, the start of the app, or a choice of the user). WorkManager itself stops the worker when the
 * connection goes or storage is low, and starts it again when both are back.
 *
 * The run is foreground work of type `dataSync` with a silent notification. Without it the OEM power
 * manager freezes the app a few seconds after the screen closes, and the system stops the worker
 * again and again. The system can refuse the foreground start; the run then goes on as background
 * work. A stop is logged with its reason.
 */
public class RegionMapWorker(
    context: Context,
    params: WorkerParameters,
    private val controller: RegionMapController,
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) : CoroutineWorker(context, params) {

    private val notice = RegionDownloadNotice(context)

    /** False after the system refused the foreground start: the run goes on in the background. */
    @Volatile
    private var foreground = false

    override suspend fun getForegroundInfo(): ForegroundInfo = notice.foregroundInfo(controller.status.value)

    override suspend fun doWork(): Result {
        log("Region download work started")
        try {
            return coroutineScope {
                startForeground()
                val progress = launch { controller.status.collect { showProgress(it) } }
                try {
                    when (controller.runPending()) {
                        RegionRunOutcome.Done -> Result.success()
                        // The rows stay pending. The next event queues the work again.
                        RegionRunOutcome.Stopped -> Result.failure()
                    }
                } finally {
                    progress.cancel()
                }
            }.also { log("Region download work ended: $it") }
        } catch (e: CancellationException) {
            log("Region download work stopped, reason $stopReason")
            throw e
        }
    }

    private suspend fun startForeground() {
        try {
            setForeground(notice.foregroundInfo(controller.status.value))
            foreground = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            // The system refused a foreground start now. The download runs as background work.
            log("Foreground start refused: IllegalStateException")
        } catch (e: SecurityException) {
            // The foreground service permission or type is missing. The download runs as background work.
            log("Foreground start refused: SecurityException")
        }
    }

    private suspend fun showProgress(status: RegionStatus) {
        if (!foreground || status !is RegionStatus.Downloading) return
        try {
            setForeground(notice.foregroundInfo(status))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            foreground = false
            log("Foreground update refused: IllegalStateException")
        } catch (e: SecurityException) {
            foreground = false
            log("Foreground update refused: SecurityException")
        }
    }

    private companion object {
        const val TAG = "NjRegionMapWorker"
    }
}

/** Creates [RegionMapWorker]. Add it to the delegating worker factory of the app. */
public class RegionMapWorkerFactory(private val controller: () -> RegionMapController) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = if (workerClassName == RegionMapWorker::class.java.name) {
        RegionMapWorker(appContext, workerParameters, controller())
    } else {
        null
    }
}

/**
 * Queues the region work. It needs a connection of any type, home or roaming, and storage that is
 * not low. The app adds no Wi-Fi, metered or roaming condition. Only the Data Saver, the background
 * data restriction and the system roaming setting of Android can hold the work.
 */
public class RegionMapScheduler(private val workManager: WorkManager) : WorkEnqueuer {

    override fun enqueue() {
        workManager.enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request())
    }

    public companion object {
        /** The unique work name. One run at a time; it handles every pending row. */
        public const val UNIQUE_NAME: String = "region-map-download"

        /** The work request: a connection and storage that is not low. No backoff policy is set. */
        public fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<RegionMapWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .build()
    }
}
