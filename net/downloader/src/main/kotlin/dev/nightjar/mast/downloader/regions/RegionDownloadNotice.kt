package dev.nightjar.mast.downloader.regions

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.ForegroundInfo
import dev.nightjar.mast.downloader.R

/**
 * The foreground notification of the region download: a silent, low importance channel and one
 * ongoing line with the progress of the file that downloads now. It has no button and no
 * identifier; the progress is a count of megabytes.
 */
internal class RegionDownloadNotice(private val context: Context) {

    /** The foreground info for [status]. It creates the channel when it does not exist. */
    fun foregroundInfo(status: RegionStatus): ForegroundInfo {
        ensureChannel()
        return ForegroundInfo(NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun notification(status: RegionStatus): Notification {
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.nj_map_download_small_icon)
            .setLocalOnly(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentTitle(context.getString(R.string.map_download_title))
        if (status is RegionStatus.Downloading && status.totalBytes > 0) {
            val total = megabytes(status.totalBytes)
            val done = megabytes(status.doneBytes.coerceIn(0, status.totalBytes))
            builder.setContentText(
                if (done == 0) {
                    context.getString(R.string.map_download_starting, status.name)
                } else {
                    context.getString(R.string.map_download_progress, status.name, done, total)
                },
            )
            builder.setProgress(total, done, false)
        } else {
            val line = if (status is RegionStatus.Waiting) {
                R.string.map_download_waiting_plain
            } else {
                R.string.map_download_starting_plain
            }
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

    private fun megabytes(bytes: Long): Int = (bytes / BYTES_PER_MB).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    companion object {
        /** The notification channel of the map download. */
        const val CHANNEL_ID: String = "map_download"

        /** The ID of the foreground notification. One run at a time. */
        const val NOTIFICATION_ID: Int = 0x4E4A4D44

        private const val BYTES_PER_MB = 1_000_000L
    }
}
