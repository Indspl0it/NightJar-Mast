package dev.nightjar.mast.downloader.tiles.auto.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.ForegroundInfo
import dev.nightjar.mast.downloader.R

/**
 * The foreground notification of the automatic map download: a silent, low importance channel and
 * one ongoing line with the progress of the box that downloads now. It has no button and no
 * identifier; the progress is a count of tiles.
 */
internal class MapDownloadNotice(private val context: Context) {

    /** The foreground info for [status]. It creates the channel when it does not exist. */
    fun foregroundInfo(status: AutoMapStatus): ForegroundInfo {
        ensureChannel()
        return ForegroundInfo(NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun notification(status: AutoMapStatus): Notification {
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.nj_map_download_small_icon)
            .setLocalOnly(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentTitle(context.getString(R.string.map_download_title))
        if (status is AutoMapStatus.Downloading && status.totalTiles > 0) {
            val done = status.doneTiles.coerceIn(0, status.totalTiles)
            builder.setContentText(
                if (done == 0) {
                    context.getString(R.string.map_download_starting)
                } else {
                    context.getString(R.string.map_download_progress, done, status.totalTiles)
                },
            )
            builder.setProgress(status.totalTiles, done, false)
        } else {
            val line = if (status is AutoMapStatus.Waiting) R.string.map_download_waiting else R.string.map_download_starting
            builder.setContentText(context.getString(line))
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.map_download_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.map_download_channel_description)
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        /** The notification channel of the map download. */
        const val CHANNEL_ID: String = "map_download"

        /** The ID of the foreground notification. One automatic run at a time. */
        const val NOTIFICATION_ID: Int = 0x4E4A4D44
    }
}
