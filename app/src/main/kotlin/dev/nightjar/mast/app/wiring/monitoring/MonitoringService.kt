package dev.nightjar.mast.app.wiring.monitoring

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.channel.ChannelRegistrar
import dev.nightjar.mast.alerts.channel.SystemChannelSink
import dev.nightjar.mast.alerts.system.LevelWord
import dev.nightjar.mast.alerts.system.MonitoringWord
import dev.nightjar.mast.alerts.system.NoticeIds
import dev.nightjar.mast.alerts.system.NoticeKey
import dev.nightjar.mast.alerts.system.SystemNotices
import dev.nightjar.mast.app.wiring.surface.SurfaceProtectionSource
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The monitoring foreground service. It does no monitoring work itself.
 *
 * While monitoring is on, the service keeps the app process in the foreground state. Without it,
 * Android freezes the process some time after the last screen closes, and the event pipeline (bridge
 * events, detectors, findings, notices) stops until the user opens the app. The service holds no
 * wakelock of its own, and no thread or timer. Its one coroutine follows the monitoring state and
 * the level for the notification text ("Live · Prevent"), on the main thread, from [onCreate] to
 * [onDestroy].
 *
 * - The type is `specialUse`. The other types do not fit a monitor of the mobile network: `dataSync`
 *   ends after a time limit (six hours a day from Android 15), `location` needs a location grant
 *   that is not always held, `phoneCall` and `connectedDevice` need a call or a device, and
 *   `systemExempted` is for system roles. `specialUse` has no time limit. NightJar is not
 *   distributed through Google Play, so no store review of the declared use applies.
 * - [startForeground] runs in [onCreate] and again in [onStartCommand]. A stop that comes right after
 *   a start must not leave a started service without a foreground call: Android ends the app for that.
 * - The notification comes from [SystemNotices] (minimum importance): "Live · Prevent" when the state
 *   and the level are known, else "Monitoring".
 *   If the user denied the notification permission, the service still runs: Android only hides
 *   the notification.
 * - [START_STICKY] only lets Android bring the service back after it ended the process. It is not
 *   a retry of ours.
 * - If the foreground call fails (the system refuses it), the service reports that to
 *   [MonitoringSignals]. It does not stop itself (see [enterForeground]). The controller then shows
 *   the refusal in Health and tries once at the next wake event.
 * - [onDestroy] reports the end of the service to [MonitoringSignals], so a service that the system
 *   stopped without ending the process no longer reads as running, and the next wake starts it.
 */
class MonitoringService : Service() {

    /** The dependencies of the service. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun systemNotices(): SystemNotices

        fun monitoringSignals(): MonitoringSignals

        fun surfaceProtectionSource(): SurfaceProtectionSource
    }

    // Lives from onCreate to onDestroy. Main thread: notify and onDestroy never run at the same time.
    private var scope: CoroutineScope? = null

    // The newest monitoring and level words. Read and written on the main thread only.
    private var words: Words = Words(null, null)

    override fun onCreate() {
        super.onCreate()
        // The channel exists already (the app start creates it). Creating it again is harmless, and
        // a foreground notification on a missing channel ends the app.
        try {
            ChannelRegistrar(SystemChannelSink(applicationContext)).registerAll()
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The monitoring channel could not be created.")
        }
        enterForeground()
        followWords()
    }

    /**
     * Shows the monitoring state and the level in the notification ("Live · Prevent") and posts it
     * again on each change of either word. It follows the surface state, which the tile and the
     * widget already collect, so it adds no new source and no timer. It stops in [onDestroy].
     */
    private fun followWords() {
        val source = try {
            dependencies()?.surfaceProtectionSource()
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The monitoring words cannot be read. The notification keeps its fixed text.")
            null
        } ?: return
        val serviceScope = MainScope()
        scope = serviceScope
        serviceScope.launch {
            source.states()
                .map { state ->
                    Words(state.health?.let { MonitoringWord.of(it) }, state.level?.let { LevelWord.of(it) })
                }
                .distinctUntilChanged()
                .catch { e -> NjLog.w(TAG, "The monitoring words stopped. The notification keeps its last text.", e) }
                .collect { next ->
                    if (next != words) {
                        words = next
                        repost()
                    }
                }
        }
    }

    /** Posts the notification again with the newest words, under the foreground notification ID. */
    private fun repost() {
        val notices = dependencies()?.systemNotices() ?: return
        val notification = builtNotification(notices) ?: return
        try {
            getSystemService(NotificationManager::class.java)?.notify(notices.monitoringNotificationId, notification)
        } catch (e: RuntimeException) {
            // A refused post keeps the last text; the next change posts again.
            NjLog.w(TAG, "The monitoring notification could not be updated.")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * The service ended while the process lives: the app switched monitoring off, or the system
     * stopped the service. The controller then knows that the service no longer runs, so Health
     * shows it and the next wake event starts it again. A switch-off is ignored there.
     */
    override fun onDestroy() {
        // First stop the word updates, so no post brings the notification back after the stop.
        scope?.cancel()
        scope = null
        dependencies()?.monitoringSignals()?.serviceStopped()
        super.onDestroy()
    }

    private fun dependencies(): Dependencies? = try {
        EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java)
    } catch (e: RuntimeException) {
        NjLog.e(TAG, "The monitoring service could not read its dependencies.", e)
        null
    }

    private fun enterForeground() {
        val deps = dependencies()
        val notices = deps?.systemNotices()
        val notification = builtNotification(notices) ?: fallbackNotification()
        val id = notices?.monitoringNotificationId ?: NoticeIds.notificationId(NoticeKey.Monitoring)
        try {
            startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: RuntimeException) {
            // Includes ForegroundServiceStartNotAllowedException and a missing type permission.
            // No stopSelf() here: on some builds a service that stops before its foreground call
            // counts makes Android end the app ("did not then call startForeground"). The service
            // stays a plain started service; Android stops it as a background service, and the
            // controller shows the refusal and tries once at the next wake event.
            NjLog.w(TAG, "The monitoring service could not enter the foreground.")
            deps?.monitoringSignals()?.serviceFailed()
        }
    }

    private fun builtNotification(notices: SystemNotices?): Notification? = try {
        notices?.monitoringNotification(words.state, words.level)
    } catch (e: RuntimeException) {
        NjLog.w(TAG, "The monitoring notification could not be built.")
        null
    }

    /** A plain notice on the same channel, used only when the real one cannot be built. */
    private fun fallbackNotification(): Notification =
        Notification.Builder(this, AlertChannelId.MONITORING)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setOngoing(true)
            .build()

    /** The words of the notification. Null parts are not known and left out. */
    private data class Words(val state: MonitoringWord?, val level: LevelWord?)

    private companion object {
        const val TAG = "NightJarMonitoring"
    }
}
