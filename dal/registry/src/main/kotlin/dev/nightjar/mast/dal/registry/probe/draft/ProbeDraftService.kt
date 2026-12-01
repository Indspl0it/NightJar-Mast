package dev.nightjar.mast.dal.registry.probe.draft

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dev.nightjar.mast.dal.registry.R
import dev.nightjar.mast.dal.registry.probe.checks.Evidence
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * What the app gives the draft service. The application class implements it, so this module needs
 * no injection framework and no central list.
 */
interface ProbeDraftHost {
    /** The drafter that makes the draft. */
    fun probeDrafter(): ProbeDrafter

    /** The dispatcher that the draft runs on. */
    val probeDraftDispatcher: CoroutineDispatcher
}

/**
 * Makes a draft device profile on the phone and writes it into the app files folder (see
 * [DraftOutput]), for the host CLI or the Research screen.
 *
 * - The service is not exported. Only the app itself and root can start it. The host CLI must
 *   start it through su, for example
 *   `adb shell su -c am start-foreground-service -n <app>/<this class> --es mode draft`.
 *   A plain `adb shell am` start runs as the shell user and is refused.
 * - The only mode is [MODE_DRAFT]. Any other start writes the status `failed` with the reason
 *   `unknown_mode` and does nothing else.
 * - One draft runs at a time. A start during a run joins it: the running draft writes the status.
 * - The run is read-only (see [ProbeDrafter]) and has a limit of [RUN_LIMIT].
 * - The service runs in the foreground with a quiet notification while it works, and stops itself
 *   when the status is written.
 */
class ProbeDraftService : Service() {
    private var scope: CoroutineScope? = null
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        val output = DraftOutput(outputDir())
        if (intent?.getStringExtra(EXTRA_MODE) != MODE_DRAFT) {
            if (job?.isActive != true) {
                output.writeFailed(REASON_UNKNOWN_MODE)
                finish(startId)
            }
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY
        val host = application as? ProbeDraftHost
        if (host == null) {
            output.writeFailed(REASON_NO_HOST)
            finish(startId)
            return START_NOT_STICKY
        }
        val runScope = scope ?: CoroutineScope(SupervisorJob() + host.probeDraftDispatcher).also { scope = it }
        job = runScope.launch { runDraft(host, output, startId) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    private suspend fun runDraft(host: ProbeDraftHost, output: DraftOutput, startId: Int) {
        try {
            output.markRunning(System.currentTimeMillis())
            val result = withTimeout(RUN_LIMIT) { host.probeDrafter().draftProfile() }
            output.writeDone(result)
        } catch (e: TimeoutCancellationException) {
            output.writeFailed(REASON_TIMEOUT)
        } catch (e: CancellationException) {
            output.writeFailed(REASON_CANCELLED)
            throw e
        } catch (e: IOException) {
            output.writeFailed(REASON_WRITE_FAILED)
        } catch (e: Exception) {
            output.writeFailed(Evidence.errorName(e))
        } finally {
            finish(startId)
        }
    }

    private fun finish(startId: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun outputDir(): File = File(filesDir, OUTPUT_DIR)

    private fun startInForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.probe_draft_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager?.createNotificationChannel(channel)
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.probe_draft_running_title))
            .setContentText(getString(R.string.probe_draft_running_text))
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    companion object {
        /** The intent extra that names the mode. */
        const val EXTRA_MODE: String = "mode"

        /** The draft mode, the only mode. */
        const val MODE_DRAFT: String = "draft"

        /** The folder under the app files folder that holds the draft and its status. */
        const val OUTPUT_DIR: String = "probe"

        /** The longest draft run. The capability probe and the tree walk fit well inside it. */
        val RUN_LIMIT: Duration = 2.minutes

        const val REASON_UNKNOWN_MODE: String = "unknown_mode"
        const val REASON_NO_HOST: String = "no_host"
        const val REASON_TIMEOUT: String = "timeout"
        const val REASON_CANCELLED: String = "cancelled"
        const val REASON_WRITE_FAILED: String = "write_failed"

        private const val CHANNEL_ID: String = "probe_draft"
        private const val NOTIFICATION_ID: Int = 0x4E4A_0D01
    }
}
