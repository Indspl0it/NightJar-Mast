package dev.nightjar.mast.recorder.replay.runner

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.replay.source.RecordedEventReader
import java.util.Optional
import kotlin.coroutines.cancellation.CancellationException

/**
 * Runs one replay as a foreground job of type `dataSync` ([ReplayRunner.run]).
 *
 * - Input: the run ID ([ReplayWork.KEY_RUN_ID]).
 * - Progress: [ReplayWork.progressData] after each saved segment, and the foreground notification.
 * - Cancel: [ReplayWork.cancel] marks the run cancelled and stops the job.
 * - Resume: WorkManager keeps the job over process death and starts it again. The run continues
 *   from its last saved segment.
 *
 * The foreground start can be refused (for example, when the app is in the background on a new
 * Android version). The replay then runs as normal background work.
 *
 * The pipeline, the store and the notification are optional bindings. Without the pipeline or the
 * store the job cannot run and fails. Without the notification it runs in the background.
 */
@HiltWorker
class ReplayWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val store: Optional<ReplayRunStore>,
    private val pipeline: Optional<ReplayPipeline>,
    private val notice: Optional<ReplayForegroundNotice>,
    private val reader: RecordedEventReader,
    private val clock: Clock,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val runId = inputData.getLong(ReplayWork.KEY_RUN_ID, 0L)
        if (runId <= 0L || !store.isPresent || !pipeline.isPresent) return Result.failure()
        val runner = ReplayRunner(store.get(), pipeline.get(), reader, clock)
        val outcome = runner.run(runId) { progress -> report(progress) }
        return when (ReplayWork.result(outcome)) {
            ReplayWork.Decision.SUCCESS -> Result.success(ReplayWork.outcomeData(outcome))
            // The run stays unfinished with its saved segments. No timer starts it again: the app
            // starts the unfinished runs at its next start, or the user starts it again.
            ReplayWork.Decision.RETRY -> Result.failure(ReplayWork.outcomeData(outcome))
            ReplayWork.Decision.FAILURE -> Result.failure(ReplayWork.outcomeData(outcome))
        }
    }

    private suspend fun report(progress: ReplayProgress) {
        try {
            setProgress(ReplayWork.progressData(progress))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Progress is only for display. The run goes on without it.
        }
        if (!notice.isPresent) return
        try {
            setForeground(
                ForegroundInfo(
                    ReplayWork.NOTIFICATION_ID,
                    notice.get().notification(progress),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            // The system refused a foreground start now. The replay runs as background work.
        } catch (e: SecurityException) {
            // The foreground service permission or type is missing. The replay runs as background work.
        }
    }
}

/** Scheduling and the result mapping of the replay job, without a worker instance. */
object ReplayWork {
    /** The input key of the run ID. */
    const val KEY_RUN_ID: String = "run_id"

    /** Progress keys. */
    const val KEY_SEGMENTS_DONE: String = "segments_done"
    const val KEY_SEGMENTS_TOTAL: String = "segments_total"
    const val KEY_EVENTS: String = "events_replayed"
    const val KEY_POSITION_MS: String = "position_ms"
    const val KEY_PERCENT: String = "percent"

    /** The output key of the outcome name. */
    const val KEY_OUTCOME: String = "outcome"

    /** The tag of every replay job. */
    const val TAG: String = "nightjar-replay"

    /** The ID of the foreground notification. One replay runs at a time in the foreground. */
    const val NOTIFICATION_ID: Int = 0x4E4A5250

    /** What the worker reports for an outcome. */
    enum class Decision { SUCCESS, RETRY, FAILURE }

    /** The unique job name of run [runId]. */
    fun workName(runId: Long): String = "nightjar-replay-$runId"

    /** Maps a runner outcome to the job result. */
    fun result(outcome: ReplayOutcome): Decision = when (outcome) {
        ReplayOutcome.COMPLETE, ReplayOutcome.CANCELLED -> Decision.SUCCESS
        ReplayOutcome.RETRY -> Decision.RETRY
        ReplayOutcome.FAILED, ReplayOutcome.MISSING -> Decision.FAILURE
    }

    fun progressData(progress: ReplayProgress): Data = Data.Builder()
        .putLong(KEY_RUN_ID, progress.runId)
        .putInt(KEY_SEGMENTS_DONE, progress.segmentsDone)
        .putInt(KEY_SEGMENTS_TOTAL, progress.segmentsTotal)
        .putLong(KEY_EVENTS, progress.eventsReplayed)
        .putLong(KEY_POSITION_MS, progress.positionMs)
        .putInt(KEY_PERCENT, progress.percent)
        .build()

    fun outcomeData(outcome: ReplayOutcome): Data = Data.Builder().putString(KEY_OUTCOME, outcome.name).build()

    /**
     * Queues the job of run [runId]. A job that is queued or running for that run already stays
     * (KEEP), so a second call never starts a second copy.
     */
    fun enqueue(workManager: WorkManager, runId: Long) {
        require(runId > 0L) { "A run ID is 1 or more: $runId" }
        val request = OneTimeWorkRequestBuilder<ReplayWorker>()
            .setInputData(Data.Builder().putLong(KEY_RUN_ID, runId).build())
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(workName(runId), ExistingWorkPolicy.KEEP, request)
    }

    /** Saves a queued run for [request], queues its job and returns the run ID. */
    suspend fun start(runner: ReplayRunner, workManager: WorkManager, request: ReplayRequest): Long {
        val id = runner.start(request)
        enqueue(workManager, id)
        return id
    }

    /** Marks run [runId] cancelled, then stops its job. */
    suspend fun cancel(runner: ReplayRunner, workManager: WorkManager, runId: Long): ReplayCancel {
        val result = runner.cancel(runId)
        workManager.cancelUniqueWork(workName(runId))
        return result
    }

    /**
     * Queues the job of every queued or running run again, for example at app start after the job
     * list was cleared. A job that is still queued stays (KEEP).
     */
    suspend fun resumeUnfinished(runner: ReplayRunner, workManager: WorkManager): Int {
        val ids = runner.unfinished()
        ids.forEach { enqueue(workManager, it) }
        return ids.size
    }
}
