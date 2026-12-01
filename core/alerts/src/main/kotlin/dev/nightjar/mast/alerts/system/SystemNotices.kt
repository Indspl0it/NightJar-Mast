package dev.nightjar.mast.alerts.system

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.core.api.nav.Route

/** Where system notices go. The app uses [SystemNoticeSink]; tests use a recording fake. */
interface NoticeSink {
    /** Posts or replaces the notification [tag] / [id]. */
    fun notify(tag: String, id: Int, notification: Notification)

    /** Removes the notification [tag] / [id]. Removing a notification that is not shown is a no-op. */
    fun cancel(tag: String, id: Int)

    /** True when a notification on [channelId] can show now. */
    fun canPost(channelId: String): Boolean
}

/** The [NoticeSink] of the device. */
class SystemNoticeSink(context: Context) : NoticeSink {
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    override fun notify(tag: String, id: Int, notification: Notification) = manager.notify(tag, id, notification)

    override fun cancel(tag: String, id: Int) = manager.cancel(tag, id)

    override fun canPost(channelId: String): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(channelId) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }
}

/** The result of [SystemNotices.post]. */
enum class PostResult {
    /** The notice was handed to the system. */
    POSTED,

    /** Notifications or the channel of the notice are off. Nothing was posted. */
    BLOCKED,

    /** Building or posting failed. Nothing was posted. */
    FAILED,
}

/**
 * The one API for notifications that are not about an incident.
 *
 * Rules:
 * - Each notice type has a fixed channel, fixed words, fixed taps and a fixed ID ([NoticeIds]).
 * - No tap changes radio or modem state: every tap opens a screen or the share sheet. Restoring
 *   lockdown always goes through the lockdown sheet.
 * - Every notice is local only, so it is never bridged to a watch or another device.
 *
 * @param context The application context.
 * @param sink Where the notices go.
 * @param wallClockMs The wall clock, in milliseconds since the Unix epoch.
 * @param smallIcon The status bar icon of the app. It must be a monochrome drawable resource.
 * @param gate The user's switches for the alerts about NightJar itself. A notice of a switched-off
 *   kind is not posted ([PostResult.BLOCKED]).
 */
class SystemNotices(
    private val context: Context,
    private val sink: NoticeSink,
    private val wallClockMs: () -> Long,
    private val smallIcon: Int,
    private val gate: SelfAlertGate = SelfAlertGate.ALLOW_ALL,
) {
    init {
        require(smallIcon != 0) { "System notices need a small icon resource." }
    }

    /** Builds and posts [notice]. Never throws. */
    fun post(notice: SystemNotice): PostResult = try {
        val kind = notice.selfAlertKind()
        if (kind != null && !gate.allows(kind)) return PostResult.BLOCKED
        val built = build(notice)
        val channel = built.channelId
        if (!sink.canPost(channel)) {
            PostResult.BLOCKED
        } else {
            sink.notify(NoticeIds.TAG, NoticeIds.notificationId(notice.key), built)
            PostResult.POSTED
        }
    } catch (e: Exception) {
        PostResult.FAILED
    }

    /** Removes the notice with [key]. Returns false when the removal failed. Never throws. */
    fun cancel(key: NoticeKey): Boolean = try {
        sink.cancel(NoticeIds.TAG, NoticeIds.notificationId(key))
        true
    } catch (e: Exception) {
        false
    }

    /**
     * The notification of the monitoring foreground service. The service passes it with
     * [monitoringNotificationId] to `startForeground`.
     */
    fun monitoringNotification(): Notification = build(SystemNotice.MonitoringService)

    /**
     * The notification of the monitoring foreground service with its state and level: "Live · Prevent".
     * The service posts it again with the same [monitoringNotificationId] when either one changes. A
     * part that is not known is left out. With neither, the text is the fixed monitoring text.
     */
    fun monitoringNotification(state: MonitoringWord?, level: LevelWord?): Notification {
        val parts = listOfNotNull(
            state?.let { context.getString(it.text) },
            level?.let { context.getString(it.text) },
        )
        if (parts.isEmpty()) return monitoringNotification()
        return monitoring(parts.joinToString(" · "))
    }

    /** The notification ID of the monitoring foreground service. Never zero. */
    val monitoringNotificationId: Int get() = NoticeIds.notificationId(NoticeKey.Monitoring)

    /** Builds the notification of [notice] without posting it. */
    fun build(notice: SystemNotice): Notification = when (notice) {
        is SystemNotice.LockdownActive -> lockdown(notice)
        SystemNotice.MonitoringService -> monitoring()
        is SystemNotice.HealthDegraded -> health(notice)
        is SystemNotice.ResearchActive -> research(notice)
        is SystemNotice.ExportReady -> export(notice)
        is SystemNotice.ChangeFailed -> changeFailed(notice)
    }

    private fun changeFailed(n: SystemNotice.ChangeFailed): Notification {
        val (fixedSubject, reason) = when (n.change) {
            FailedChange.BLOCK_2G -> R.string.system_change_block_2g to R.string.system_change_failed_block_2g
            FailedChange.REQUIRE_ENCRYPTION ->
                R.string.system_change_require_encryption to R.string.system_change_failed_require_encryption
            FailedChange.LIMIT_LOCATION_REQUESTS ->
                R.string.system_change_limit_location to R.string.system_change_failed_limit_location
            FailedChange.MARK_UNTRUSTED ->
                R.string.system_change_mark_untrusted to R.string.system_change_failed_mark_untrusted
            FailedChange.OTHER -> R.string.system_change_other to R.string.system_change_failed_other
        }
        // A feature without words of its own is named by its title ("Block 3G failed on SIM 1").
        val subject = (if (n.change == FailedChange.OTHER) featureTitle(n.featureId) else null)
            ?: context.getString(fixedSubject)
        val real = n.sims.filterNot { it.isDevice }
        val title = when {
            real.isEmpty() -> context.getString(R.string.system_change_failed_title, subject)
            real.size == 1 -> context.getString(
                R.string.system_change_failed_title_on,
                subject,
                context.getString(R.string.alert_sim_one, (real.single().index + 1).toString()),
            )
            else -> context.getString(
                R.string.system_change_failed_title_on,
                subject,
                context.getString(R.string.system_change_failed_both_sims),
            )
        }
        return base(AlertChannelId.PROTECTION, n.key, Route.Protect)
            .setContentTitle(title)
            .setContentText(context.getString(reason))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setWhen(now())
            .setShowWhen(true)
            .addAction(action(n.key, NoticeAction.OPEN_PROTECT, R.string.system_action_open_protect, Route.Protect))
            .build()
    }

    /**
     * The title of feature [featureId] (`feature_<id>_title` in the app resources), or null when the
     * feature has no title. Feature titles live with each feature, so the lookup is by name.
     */
    @SuppressLint("DiscouragedApi")
    private fun featureTitle(featureId: String): String? {
        val id = context.resources.getIdentifier("feature_${featureId}_title", "string", context.packageName)
        return if (id == 0) null else context.getString(id)
    }

    private fun lockdown(n: SystemNotice.LockdownActive): Notification {
        val text = if (n.sims.isEmpty()) {
            context.getString(R.string.system_lockdown_text_all)
        } else {
            context.resources.getQuantityString(R.plurals.system_lockdown_text_sims, n.sims.size, n.sims.size)
        }
        val sheet = Route.LockdownSheet(n.sims.singleOrNull()?.index)
        return base(AlertChannelId.PROTECTION, n.key, Route.Protect)
            .setContentTitle(context.getString(R.string.system_lockdown_title))
            .setContentText(text)
            .setOngoing(true)
            .countdownTo(n.endsAt)
            .addAction(action(n.key, NoticeAction.RESTORE, R.string.system_action_restore, sheet))
            .build()
    }

    private fun monitoring(text: String = context.getString(R.string.system_monitoring_text)): Notification =
        base(AlertChannelId.MONITORING, NoticeKey.Monitoring, Route.Status)
            .setContentText(text)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()

    private fun health(n: SystemNotice.HealthDegraded): Notification {
        val (title, text) = if (n.reasonKey == SystemNotice.HealthDegraded.REASON_STORE_KEY_LOST) {
            R.string.system_health_store_key_lost_title to R.string.system_health_store_key_lost_text
        } else {
            R.string.system_health_title to R.string.system_health_text
        }
        return base(AlertChannelId.HEALTH, n.key, Route.Health)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(text))
            .setAutoCancel(true)
            .build()
    }

    private fun research(n: SystemNotice.ResearchActive): Notification {
        val (title, text) = when (n.kind) {
            ResearchKind.CAPTURE -> R.string.system_research_capture_title to R.string.system_research_capture_text
            ResearchKind.LOG_MASK -> R.string.system_research_log_mask_title to R.string.system_research_log_mask_text
        }
        return base(AlertChannelId.RESEARCH, n.key, Route.Research)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(text))
            .setOngoing(true)
            .build()
    }

    private fun export(n: SystemNotice.ExportReady): Notification {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = n.mimeType
            putExtra(Intent.EXTRA_STREAM, n.shareUri)
            clipData = ClipData.newRawUri(null, n.shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(send, context.getString(R.string.system_export_share_title))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(
            context,
            NoticeIds.requestCode(n.key, NoticeAction.OPEN),
            chooser,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return builder(AlertChannelId.EXPORTS)
            .setContentIntent(tap)
            .setContentTitle(context.getString(R.string.system_export_title))
            .setContentText(context.getString(R.string.system_export_text))
            .setAutoCancel(true)
            .build()
    }

    private fun base(channel: String, key: NoticeKey, tapRoute: Route): Notification.Builder =
        builder(channel).setContentIntent(routeIntent(key, NoticeAction.OPEN, tapRoute))

    private fun builder(channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)

    private fun action(key: NoticeKey, action: NoticeAction, label: Int, route: Route): Notification.Action =
        Notification.Action.Builder(null, context.getString(label), routeIntent(key, action, route)).build()

    private fun routeIntent(key: NoticeKey, action: NoticeAction, route: Route): PendingIntent =
        PendingIntent.getActivity(
            context,
            NoticeIds.requestCode(key, action),
            RouteIntents.open(context, route, RouteBackstack.NONE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Adds a countdown to [endsAt] when it is in the future. A past or absent end shows no time. */
    private fun Notification.Builder.countdownTo(endsAt: Long?): Notification.Builder {
        if (endsAt == null || endsAt <= now()) return this
        return setWhen(endsAt).setShowWhen(true).setUsesChronometer(true).setChronometerCountDown(true)
    }

    private fun now(): Long = try {
        wallClockMs()
    } catch (e: Exception) {
        Long.MAX_VALUE
    }
}
