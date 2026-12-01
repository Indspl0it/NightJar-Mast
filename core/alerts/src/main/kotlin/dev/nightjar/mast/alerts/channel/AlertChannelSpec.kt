package dev.nightjar.mast.alerts.channel

import android.app.NotificationManager
import androidx.annotation.StringRes
import dev.nightjar.mast.alerts.R

/** How loud a channel is. Only a heads-up channel makes sound and vibration. */
enum class ChannelLoudness { SILENT, DEFAULT_SOUND_AND_VIBRATION }

/**
 * One notification channel. [importance] uses the `NotificationManager.IMPORTANCE_*` values.
 * The "ongoing" flag of the protection and research channels belongs to each posted
 * notification, not to the channel, so the poster sets it.
 */
data class AlertChannelSpec(
    val id: String,
    @StringRes val nameRes: Int,
    @StringRes val descriptionRes: Int,
    val importance: Int,
    val loudness: ChannelLoudness,
)

/** The nine channels of the app. */
object AlertChannels {
    val all: List<AlertChannelSpec> = listOf(
        quiet(AlertChannelId.WORTH, R.string.alert_channel_worth_name, R.string.alert_channel_worth_description),
        quiet(AlertChannelId.NORMAL, R.string.alert_channel_normal_name, R.string.alert_channel_normal_description),
        quiet(AlertChannelId.DIGEST, R.string.alert_channel_digest_name, R.string.alert_channel_digest_description),
        quiet(
            AlertChannelId.PROTECTION,
            R.string.alert_channel_protection_name,
            R.string.alert_channel_protection_description,
        ),
        quiet(AlertChannelId.HEALTH, R.string.alert_channel_health_name, R.string.alert_channel_health_description),
        quiet(
            AlertChannelId.RESEARCH,
            R.string.alert_channel_research_name,
            R.string.alert_channel_research_description,
        ),
        quiet(AlertChannelId.EXPORTS, R.string.alert_channel_exports_name, R.string.alert_channel_exports_description),
        AlertChannelSpec(
            AlertChannelId.MONITORING,
            R.string.alert_channel_monitoring_name,
            R.string.alert_channel_monitoring_description,
            NotificationManager.IMPORTANCE_MIN,
            ChannelLoudness.SILENT,
        ),
        AlertChannelSpec(
            AlertChannelId.LIKELY,
            R.string.alert_channel_likely_name,
            R.string.alert_channel_likely_description,
            NotificationManager.IMPORTANCE_HIGH,
            ChannelLoudness.DEFAULT_SOUND_AND_VIBRATION,
        ),
    )

    private fun quiet(id: String, nameRes: Int, descriptionRes: Int) = AlertChannelSpec(
        id,
        nameRes,
        descriptionRes,
        NotificationManager.IMPORTANCE_LOW,
        ChannelLoudness.SILENT,
    )
}
