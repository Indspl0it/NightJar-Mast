package dev.nightjar.mast.alerts.settings

import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey

/** How many alerts the user wants. */
enum class AlertFrequency { FEWER, BALANCED, MORE }

/**
 * The alert settings of the user.
 *
 * [digestMinuteOfDay] is the local time of the morning summary, in minutes after midnight.
 *
 * The three verdict switches come from the Notifications screen (see [AlertTogglePrefs]):
 * - [likelyAttackNotify]: false gives no notification for a threat. The incident still shows
 *   in the app.
 * - [worthALookDigest]: true holds every "suspicious" alert for the morning digest, at each
 *   frequency.
 * - [backToNormalNotify]: false removes the alert of a closed incident with no "back to normal"
 *   notification.
 */
data class AlertSettings(
    val frequency: AlertFrequency = DEFAULT_FREQUENCY,
    val digestMinuteOfDay: Int = DEFAULT_DIGEST_MINUTE_OF_DAY,
    val likelyAttackNotify: Boolean = true,
    val worthALookDigest: Boolean = false,
    val backToNormalNotify: Boolean = true,
) {
    init {
        require(digestMinuteOfDay in 0 until MINUTES_PER_DAY) {
            "Digest time must be 0 to 1439 minutes after midnight."
        }
    }

    val digestHour: Int get() = digestMinuteOfDay / MINUTES_PER_HOUR
    val digestMinute: Int get() = digestMinuteOfDay % MINUTES_PER_HOUR

    companion object {
        val DEFAULT_FREQUENCY = AlertFrequency.BALANCED
        const val DEFAULT_DIGEST_MINUTE_OF_DAY = 8 * 60
        const val MINUTES_PER_HOUR = 60
        const val MINUTES_PER_DAY = 24 * MINUTES_PER_HOUR

        /** Builds a setting from a clock time, for example 08:00. */
        fun digestAt(hour: Int, minute: Int): Int {
            require(hour in 0..23 && minute in 0..59) { "Digest time is not a valid clock time." }
            return hour * MINUTES_PER_HOUR + minute
        }
    }
}

/**
 * The keys of the verdict switches of the Notifications screen in the app settings store. The
 * screen writes them, and the alert pipeline reads them into [AlertSettings].
 */
object AlertTogglePrefs {
    /** Notify a threat. On by default. */
    val LIKELY_ATTACK: PrefKey<Boolean> = PrefKey("alerts.notify_likely_attack", true, PrefCodec.BOOLEAN)

    /** How a "suspicious" alert reaches the user: [WORTH_SILENT] or [WORTH_DIGEST]. */
    val WORTH_A_LOOK: PrefKey<String> = PrefKey("alerts.notify_worth_a_look", WORTH_SILENT, PrefCodec.STRING)

    /** Notify the end of an alert. On by default. */
    val BACK_TO_NORMAL: PrefKey<Boolean> = PrefKey("alerts.notify_back_to_normal", true, PrefCodec.BOOLEAN)

    /** A silent notification at once. */
    const val WORTH_SILENT: String = "silent"

    /** Held for the morning digest. */
    const val WORTH_DIGEST: String = "digest"

    /** [settings] with the three switches. An unknown "suspicious" value reads as silent. */
    fun apply(settings: AlertSettings, likelyAttack: Boolean, worthALook: String, backToNormal: Boolean): AlertSettings =
        settings.copy(
            likelyAttackNotify = likelyAttack,
            worthALookDigest = worthALook == WORTH_DIGEST,
            backToNormalNotify = backToNormal,
        )
}
