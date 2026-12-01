package dev.nightjar.mast.alerts.channel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/** Creates channels with the system [NotificationManager]. */
class SystemChannelSink(private val context: Context) : ChannelSink {

    override fun create(spec: AlertChannelSpec) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val loud = spec.loudness == ChannelLoudness.DEFAULT_SOUND_AND_VIBRATION
        val channel = NotificationChannel(
            spec.id,
            context.getString(spec.nameRes),
            spec.importance,
        ).apply {
            description = context.getString(spec.descriptionRes)
            enableVibration(loud)
            if (!loud) setSound(null, null)
            // Heads-up channels keep the default badge. Quiet channels show no badge.
            if (!loud) setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}
