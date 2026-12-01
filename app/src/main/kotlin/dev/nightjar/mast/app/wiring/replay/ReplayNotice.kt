package dev.nightjar.mast.app.wiring.replay

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.recorder.replay.runner.ReplayForegroundNotice
import dev.nightjar.mast.recorder.replay.runner.ReplayProgress
import dev.nightjar.mast.recorder.replay.runner.ReplayRunner
import dev.nightjar.mast.recorder.replay.runner.ReplayWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The foreground notification of a running replay, on the research channel.
 *
 * - It shows the finished part as a progress bar and as text. It is silent after the first post.
 * - The "Stop" button sends an explicit broadcast to [ReplayStopReceiver] with the run ID. Only
 *   this app can reach the receiver.
 */
class ReplayProgressNotice(
    private val context: Context,
    private val smallIcon: Int,
) : ReplayForegroundNotice {
    init {
        require(smallIcon != 0) { "The replay notice needs a small icon resource." }
    }

    override fun notification(progress: ReplayProgress): Notification {
        val percent = progress.percent
        val text = if (progress.segmentsDone <= 0) {
            context.getString(R.string.replay_run_starting)
        } else {
            context.getString(R.string.replay_run_progress, percent)
        }
        val stop = PendingIntent.getBroadcast(
            context,
            requestCodeOf(progress.runId),
            Intent(context, ReplayStopReceiver::class.java)
                .setAction(ReplayStopReceiver.ACTION_STOP)
                .putExtra(ReplayStopReceiver.EXTRA_RUN_ID, progress.runId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = Notification.Action.Builder(null, context.getString(R.string.replay_run_stop), stop).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentTitle(context.getString(R.string.replay_run_title))
            .setContentText(text)
            .setProgress(MAX_PROGRESS, percent.coerceIn(0, MAX_PROGRESS), progress.segmentsTotal <= 0)
            .addAction(action)
            .build()
    }

    companion object {
        /** The channel: research tools. */
        const val CHANNEL: String = AlertChannelId.RESEARCH

        private const val MAX_PROGRESS = 100

        /** Negative request codes, apart from the incident and system codes. One code per run. */
        private const val REQUEST_BASE: Int = -72_000_000

        internal fun requestCodeOf(runId: Long): Int = REQUEST_BASE - (runId % 1_000_000L).toInt()
    }
}

/**
 * Receives the "Stop" button of the replay notice. It marks the run cancelled and stops its job
 * ([ReplayWork.cancel]) in the app scope. It is not exported. A broadcast with another action or
 * no run ID does nothing.
 */
class ReplayStopReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun replayRunner(): ReplayRunner

        @AppStartScope
        fun scope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        val runId = intent.getLongExtra(EXTRA_RUN_ID, 0L)
        if (runId <= 0L) return
        val app = context.applicationContext
        val deps = EntryPointAccessors.fromApplication(app, Dependencies::class.java)
        val runner = deps.replayRunner()
        // The cancel writes to the store, longer than a receiver may block, so it runs in the app scope.
        deps.scope().launch { ReplayWork.cancel(runner, WorkManager.getInstance(app), runId) }
    }

    companion object {
        /** The action of the "Stop" button. */
        const val ACTION_STOP: String = "dev.nightjar.mast.action.STOP_REPLAY"

        /** The run ID extra. */
        const val EXTRA_RUN_ID: String = "run_id"
    }
}
