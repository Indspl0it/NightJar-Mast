package dev.nightjar.mast.alerts.digest

import android.app.AlarmManager
import android.app.Notification
import android.content.Context
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.actions.AlertActions
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.post.NotificationTexts
import dev.nightjar.mast.alerts.post.PostSink
import dev.nightjar.mast.alerts.route.RouteIntents

/**
 * Builds and posts the morning digest notification on the digest channel.
 *
 * - The title counts the items ("2 alerts held overnight"). The inbox lines give the verdict word, or "Back to
 *   normal" for an incident that closed, then the SIM: "Suspicious · SIM 1". At most [MAX_LINES] lines show,
 *   then "And n more".
 * - It is private on the lock screen: the public version shows only "NightJar".
 * - It is quiet: the digest channel never makes a sound, and it alerts only once.
 * - The tap opens the timeline of the digest day.
 * - A failure to build or post is caught and returned as [DigestPostResult.FAILED].
 */
class DigestPoster(private val context: Context, private val sink: PostSink) : DigestSink {

    override fun post(digest: Digest): DigestPostResult {
        if (!sink.canPost(AlertChannelId.DIGEST)) return DigestPostResult.BLOCKED
        return try {
            sink.notify(TAG, ID, build(digest))
            DigestPostResult.POSTED
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            DigestPostResult.FAILED
        }
    }

    /** The digest notification of [digest]. */
    internal fun build(digest: Digest): Notification {
        val count = digest.items.size
        val title = context.resources.getQuantityString(R.plurals.alert_digest_title, count, count)
        val lines = digest.items.map(::lineOf)
        val style = Notification.InboxStyle().setBigContentTitle(title)
        lines.take(MAX_LINES).forEach { style.addLine(it) }
        val hidden = count - MAX_LINES
        if (hidden > 0) {
            style.setSummaryText(context.resources.getQuantityString(R.plurals.alert_post_summary_more, hidden, hidden))
        }
        val publicVersion = Notification.Builder(context, AlertChannelId.DIGEST)
            .setSmallIcon(R.drawable.nj_alert_small_icon)
            .setContentTitle(context.getString(R.string.alert_post_public_summary))
            .setLocalOnly(true)
            .build()
        val target = AlertActions.digest(digest.day)
        return Notification.Builder(context, AlertChannelId.DIGEST)
            .setSmallIcon(R.drawable.nj_alert_small_icon)
            .setContentTitle(title)
            .setContentText(lines.first())
            .setStyle(style)
            .setWhen(digest.atMs)
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(RouteIntents.pending(context, target.route, target.backstack, REQUEST_ID, target.action))
            .build()
    }

    private fun lineOf(item: HeldItem): String {
        val word = if (item.closed) {
            context.getString(R.string.alert_resolved_title)
        } else {
            NotificationTexts.verdictWord(context, item.verdict)
        }
        return NotificationTexts.title(context, word, NotificationTexts.simLabel(context, item.sims))
    }

    companion object {
        /** The notification tag of the digest. One digest shows at a time: a new one replaces the old. */
        const val TAG: String = "nj_digest"

        /** The notification ID of the digest. */
        const val ID: Int = 1

        /** The most inbox lines. */
        const val MAX_LINES: Int = 5

        /** The pending intent request ID of the digest. It is no incident ID, so it never meets an alert's intent. */
        private const val REQUEST_ID: Long = -1L
    }
}

/**
 * The digest alarm on the system alarm service: an inexact alarm with a window, which runs its
 * callback on the main thread while the app process runs. The monitoring service keeps the process
 * running; after a restart the scheduler sets the alarm again.
 */
class SystemDigestAlarm(context: Context) : DigestAlarm {
    private val manager: AlarmManager = context.getSystemService(AlarmManager::class.java)
    private val lock = Any()
    private var listener: AlarmManager.OnAlarmListener? = null

    override fun set(atMs: Long, windowMs: Long, onAlarm: () -> Unit) {
        val callback = onAlarm
        synchronized(lock) {
            listener?.let { manager.cancel(it) }
            val next = object : AlarmManager.OnAlarmListener {
                override fun onAlarm() {
                    // Only this alarm's own entry is cleared: a newer alarm may be set already.
                    synchronized(lock) { if (listener === this) listener = null }
                    callback()
                }
            }
            listener = next
            manager.setWindow(AlarmManager.RTC, atMs, windowMs, ALARM_TAG, next, null)
        }
    }

    override fun cancel() {
        synchronized(lock) {
            listener?.let { manager.cancel(it) }
            listener = null
        }
    }

    private companion object {
        const val ALARM_TAG = "nightjar:digest"
    }
}
