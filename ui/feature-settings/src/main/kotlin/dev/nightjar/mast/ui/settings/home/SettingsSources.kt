package dev.nightjar.mast.ui.settings.home

import kotlinx.coroutines.flow.Flow

/**
 * The time of the morning summary notification. The app binds it to the digest alarm settings, so
 * the time that the screen shows is the time of the alarm. Without a binding the rows that show
 * and set the time are hidden.
 */
interface MorningSummaryStore {
    /** The stored time in minutes after midnight (0 to 1439), then every change. */
    val minuteOfDay: Flow<Int>

    /** Stores [minuteOfDay]. The alarm follows at once. */
    suspend fun set(minuteOfDay: Int)
}

/**
 * Whether research mode is on. The app binds it to the research mode state. Without a binding the
 * Research tools row shows no state word.
 */
interface ResearchModeReader {
    /** True while research mode is on. Emits the current value, then every change. */
    val enabled: Flow<Boolean>
}

/** Time of day helpers for the morning summary. Pure, for tests. */
object MorningSummaryTime {
    const val MINUTES_PER_HOUR: Int = 60
    const val MINUTES_PER_DAY: Int = 24 * MINUTES_PER_HOUR

    /** The default time, 08:00, when the store has no value. */
    const val DEFAULT_MINUTE: Int = 8 * MINUTES_PER_HOUR

    /** [minuteOfDay] as 24-hour "HH:mm". A value outside one day wraps into the day. */
    fun format(minuteOfDay: Int): String {
        val wrapped = Math.floorMod(minuteOfDay, MINUTES_PER_DAY)
        val hour = wrapped / MINUTES_PER_HOUR
        val minute = wrapped % MINUTES_PER_HOUR
        return "%02d:%02d".format(java.util.Locale.ROOT, hour, minute)
    }

    /** The minute of the day of [hour] and [minute], or null when either is out of range. */
    fun minuteOf(hour: Int, minute: Int): Int? =
        if (hour in 0..23 && minute in 0..59) hour * MINUTES_PER_HOUR + minute else null
}
