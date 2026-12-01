package dev.nightjar.mast.policy.triggers.schedule

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import java.time.DayOfWeek
import java.time.LocalTime

/** What a schedule applies while its window is open. */
sealed interface ScheduleTarget {
    /** The values of a protection level, for example Lockdown. */
    data class ToLevel(val level: Level) : ScheduleTarget

    /** Values for some features (a shield set). */
    data class ToValues(val values: Map<String, PresetValue>) : ScheduleTarget {
        init {
            require(values.isNotEmpty()) { "A shield set needs at least one feature value." }
            require(values.size <= Schedule.MAX_VALUES) { "At most ${Schedule.MAX_VALUES} feature values." }
            require(values.keys.all { Schedule.FEATURE_KEY.matches(it) }) { "A feature ID is not valid." }
        }
    }
}

/**
 * One weekly schedule, for example "Mon to Fri, 22:00 to 07:00, Lockdown".
 *
 * A window opens on each day in [days] at [start], in local wall time. It closes at [end] on the
 * same day when [end] is after [start], or on the next day when it is not (a window over midnight).
 * The times follow local wall time, also across a daylight saving time change. A start or end time
 * that does not exist on that day (the clock jumps forward) moves forward by the length of the jump.
 *
 * @property id the schedule ID: 1 to 64 characters from `a-z`, `0-9`, `_` and `-`.
 * @property days the days on which a window opens. At least one.
 * @property start the local time at which the window opens, whole minutes.
 * @property end the local time at which the window closes, whole minutes, not equal to [start].
 * @property enabled false while the user turned the schedule off.
 */
data class Schedule(
    val id: String,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime,
    val target: ScheduleTarget,
    val enabled: Boolean = true,
) {
    init {
        require(ID.matches(id)) { "A schedule ID is 1 to 64 characters from a-z, 0-9, _ and -." }
        require(days.isNotEmpty()) { "A schedule needs at least one day." }
        require(start.second == 0 && start.nano == 0) { "The start is in whole minutes." }
        require(end.second == 0 && end.nano == 0) { "The end is in whole minutes." }
        require(start != end) { "The start and the end of a schedule cannot be the same time." }
    }

    /** True when the window closes on the next day. */
    val overMidnight: Boolean
        get() = !end.isAfter(start)

    companion object {
        /** At most this many schedules are kept. */
        const val MAX_SCHEDULES: Int = 32

        /** At most this many feature values in one shield set. */
        const val MAX_VALUES: Int = 64

        val ID: Regex = Regex("^[a-z0-9_-]{1,64}$")

        /** The same rule as the feature keys of the presets. */
        val FEATURE_KEY: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}
