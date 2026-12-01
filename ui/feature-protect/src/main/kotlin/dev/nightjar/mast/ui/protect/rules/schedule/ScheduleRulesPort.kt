package dev.nightjar.mast.ui.protect.rules.schedule

import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.flow.Flow
import java.time.DayOfWeek

/**
 * One weekly schedule as the schedule rules screen shows it.
 *
 * A window opens on each day in [days] at [startMinute] and closes at [endMinute]: on the same day
 * when the end is after the start, or on the next day when it is not (a window over midnight).
 *
 * @property id The schedule ID.
 * @property days The days on which a window opens. At least one.
 * @property startMinute The start, in minutes after midnight, 0 to 1439.
 * @property endMinute The end, in minutes after midnight, 0 to 1439, not equal to the start.
 * @property level The level while the window is open, or null when the schedule applies a set of
 *   shield values instead of a level.
 * @property enabled False while the user turned the schedule off.
 */
data class ScheduleRule(
    val id: String,
    val days: Set<DayOfWeek>,
    val startMinute: Int,
    val endMinute: Int,
    val level: Level?,
    val enabled: Boolean,
)

/**
 * The schedules of the schedule trigger. The app binds it to the schedule store; the schedule
 * trigger reads the same store, so a change applies at once.
 */
interface ScheduleRulesPort {
    /** The schedules, in their stored order: the current list, then each change. */
    val schedules: Flow<List<ScheduleRule>>

    /**
     * Saves a new schedule. Returns its ID, or null when the list is full and nothing is saved.
     *
     * @throws IllegalArgumentException when [days] is empty, a minute is off the clock, or the
     *   start and the end are the same.
     * @throws java.io.IOException when the schedule cannot be stored.
     */
    suspend fun add(days: Set<DayOfWeek>, startMinute: Int, endMinute: Int, level: Level): String?

    /**
     * Changes the schedule with the ID of [rule]: its days, times, switch and, when
     * [ScheduleRule.level] is not null, its level. Returns false when no schedule has that ID.
     *
     * @throws IllegalArgumentException when the days or times of [rule] are not valid.
     * @throws java.io.IOException when the change cannot be stored.
     */
    suspend fun update(rule: ScheduleRule): Boolean

    /**
     * Deletes the schedule with [id]. Returns false when no schedule has that ID.
     *
     * @throws java.io.IOException when the change cannot be stored.
     */
    suspend fun remove(id: String): Boolean
}
