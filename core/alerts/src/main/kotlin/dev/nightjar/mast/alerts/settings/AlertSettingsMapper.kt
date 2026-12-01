package dev.nightjar.mast.alerts.settings

import dev.nightjar.mast.alerts.settings.proto.AlertFrequency as ProtoFrequency
import dev.nightjar.mast.alerts.settings.proto.AlertSettingsProto

/** Maps between the stored message and [AlertSettings]. A missing or bad value becomes the default. */
internal object AlertSettingsMapper {

    fun toDomain(proto: AlertSettingsProto): AlertSettings {
        val frequency = when (proto.frequency) {
            ProtoFrequency.ALERT_FREQUENCY_FEWER -> AlertFrequency.FEWER
            ProtoFrequency.ALERT_FREQUENCY_BALANCED -> AlertFrequency.BALANCED
            ProtoFrequency.ALERT_FREQUENCY_MORE -> AlertFrequency.MORE
            ProtoFrequency.ALERT_FREQUENCY_UNSPECIFIED -> AlertSettings.DEFAULT_FREQUENCY
        }
        val minute = proto.digest_minute_of_day
            ?.takeIf { it in 0 until AlertSettings.MINUTES_PER_DAY }
            ?: AlertSettings.DEFAULT_DIGEST_MINUTE_OF_DAY
        return AlertSettings(frequency, minute)
    }

    fun toProto(settings: AlertSettings): AlertSettingsProto = AlertSettingsProto(
        frequency = when (settings.frequency) {
            AlertFrequency.FEWER -> ProtoFrequency.ALERT_FREQUENCY_FEWER
            AlertFrequency.BALANCED -> ProtoFrequency.ALERT_FREQUENCY_BALANCED
            AlertFrequency.MORE -> ProtoFrequency.ALERT_FREQUENCY_MORE
        },
        digest_minute_of_day = settings.digestMinuteOfDay,
    )
}
