package dev.nightjar.mast.downloader.tiles.auto.work

import android.content.Context
import dev.nightjar.mast.core.api.security.NjLog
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs the automatic map downloads. It removes stale automatic boxes, then fetches every pending
 * box. There is no retry and no backoff. A run that ends early leaves the boxes pending, and the
 * next event runs them: a new place is planned, or the app starts. The work needs a connection, so
 * WorkManager itself stops the worker when the connection goes and starts it when the connection is
 * back.
 *
 * The run is foreground work of type `dataSync` with a silent notification. Without it the OEM
 * power manager freezes the app a few seconds after the screen closes, and the system stops the
 * worker again and again. The system can refuse the foreground start; the run then goes on as
 * background work. A stop is logged with its reason.
 */
public class AutoMapWorker(
    context: Context,
    params: WorkerParameters,
    private val controller: AutoMapController,
    private val log: (String) -> Unit = { NjLog.i(TAG, it) },
) : CoroutineWorker(context, params) {

    private val notice = MapDownloadNotice(context)

    /** False after the system refused the foreground start: the run goes on in the background. */
    @Volatile
    private var foreground = false

    override suspend fun getForegroundInfo(): ForegroundInfo = notice.foregroundInfo(controller.status.value)

    override suspend fun doWork(): Result {
        log("Map download work started, attempt $runAttemptCount")
        try {
            return coroutineScope {
                startForeground()
                controller.cleanUp()
                val progress = launch { controller.status.collect { showProgress(it) } }
                try {
                    when (controller.runPending()) {
                        RunOutcome.Done -> Result.success()
                        // The boxes stay pending. The next event queues the work again.
                        RunOutcome.Retry -> Result.failure()
                    }
                } finally {
                    progress.cancel()
                }
            }.also { log("Map download work ended: $it") }
        } catch (e: CancellationException) {
            log("Map download work stopped, reason $stopReason")
            throw e
        }
    }

    private suspend fun startForeground() {
        try {
            setForeground(notice.foregroundInfo(controller.status.value))
            foreground = true
            log("Map download runs as foreground work")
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

    private suspend fun showProgress(status: AutoMapStatus) {
        if (!foreground || status !is AutoMapStatus.Downloading) return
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
        const val TAG = "NjAutoMapWorker"
    }
}

/** Creates [AutoMapWorker]. Add it to the delegating worker factory of the app. */
public class AutoMapWorkerFactory(private val controller: () -> AutoMapController) : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? = if (workerClassName == AutoMapWorker::class.java.name) {
        AutoMapWorker(appContext, workerParameters, controller())
    } else {
        null
    }
}

/**
 * Queues the automatic map work. It needs only a connection: any network type, home or roaming.
 * The app adds no Wi-Fi, metered or roaming condition. Only Android's own Data Saver, background
 * data restriction and system roaming setting can hold the work.
 */
public class AutoMapScheduler(private val workManager: WorkManager) : WorkEnqueuer {

    override fun enqueue() {
        workManager.enqueueUniqueWork(UNIQUE_NAME, ExistingWorkPolicy.KEEP, request())
    }

    /** Stops the queued and the running automatic work. The next [enqueue] starts it again. */
    public fun cancel() {
        workManager.cancelUniqueWork(UNIQUE_NAME)
    }

    public companion object {
        /** The unique work name. One automatic run at a time; it handles every pending box. */
        public const val UNIQUE_NAME: String = "auto-map-download"
        /** The work request: a connection is the only constraint. */
        public fun request(): OneTimeWorkRequest = OneTimeWorkRequestBuilder<AutoMapWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
    }
}
