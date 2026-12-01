package dev.nightjar.mast.alerts.post

import android.app.Notification
import android.app.NotificationManager
import android.content.Context

/**
 * One notification of this app that the system shows now.
 *
 * @property group the group key of the notification, or null when it has none.
 * @property summary true when the notification is the summary of its group.
 * @property title the title text, or null when it has none.
 * @property text the one line text, or null when it has none.
 */
data class ActiveAlert(
    val tag: String?,
    val id: Int,
    val group: String?,
    val summary: Boolean,
    val title: CharSequence?,
    val text: CharSequence?,
)

/** Where the poster sends its notifications. Tests use an in-memory sink. */
interface PostSink {
    /** Posts or replaces the notification [tag] / [id]. */
    fun notify(tag: String, id: Int, notification: Notification)

    /** Removes the notification [tag] / [id]. Removing a notification that is not shown is a no-op. */
    fun cancel(tag: String, id: Int)

    /** True when a notification on [channelId] can show now. */
    fun canPost(channelId: String): Boolean

    /** The notifications of this app that show now. */
    fun active(): List<ActiveAlert>
}

/** The [PostSink] of the device. */
class SystemPostSink(context: Context) : PostSink {
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)

    override fun notify(tag: String, id: Int, notification: Notification) {
        manager.notify(tag, id, notification)
    }

    override fun cancel(tag: String, id: Int) {
        manager.cancel(tag, id)
    }

    override fun canPost(channelId: String): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        // A missing channel cannot show a notification. A blocked channel has importance none.
        val channel = manager.getNotificationChannel(channelId) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun active(): List<ActiveAlert> = manager.activeNotifications.map { sbn ->
        val n = sbn.notification
        ActiveAlert(
            tag = sbn.tag,
            id = sbn.id,
            group = n.group,
            summary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            title = n.extras?.getCharSequence(Notification.EXTRA_TITLE),
            text = n.extras?.getCharSequence(Notification.EXTRA_TEXT),
        )
    }
}
