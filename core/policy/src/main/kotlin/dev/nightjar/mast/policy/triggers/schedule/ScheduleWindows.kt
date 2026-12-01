package dev.nightjar.mast.policy.triggers.schedule

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * One open window of a schedule.
 *
 * @property startMs when the window opens, wall-clock milliseconds.
 * @property endMs when the window closes, wall-clock milliseconds. Always after [startMs].
 */
data class ScheduleWindow(val scheduleId: String, val startMs: Long, val endMs: Long) {
    fun contains(nowMs: Long): Boolean = nowMs in startMs until endMs
}

/**
 * The active schedules at one time, and the next time at which that can change.
 *
 * @property active the open windows with their schedules, the one that opened first first.
 * @property nextChangeMs the next time a window opens or closes, or null when no enabled schedule
 *   has a window in the coming week.
 */
data class SchedulePlan(val active: List<Pair<Schedule, ScheduleWindow>>, val nextChangeMs: Long?)

/**
 * The calendar rules of the weekly schedules. Pure functions of the schedule, the time and the time
 * zone: the same input always gives the same windows.
 *
 * Only the current time counts. A window that opened and closed while the phone was off is never
 * open later, so nothing applies after the fact.
 */
object ScheduleWindows {
    /** The window of [schedule] that opens on [date], or null when it opens on another day or is empty. */
    fun windowOn(schedule: Schedule, date: LocalDate, zone: ZoneId): ScheduleWindow? {
        if (date.dayOfWeek !in schedule.days) return null
        val endDate = if (schedule.overMidnight) date.plusDays(1) else date
        val start = epochMs(date, schedule.start, zone) ?: return null
        val end = epochMs(endDate, schedule.end, zone) ?: return null
        // A daylight saving time jump can move both times to the same instant: then there is no window.
        return if (end > start) ScheduleWindow(schedule.id, start, end) else null
    }

    /** The window of [schedule] that is open at [nowMs], or null when none is open. */
    fun activeAt(schedule: Schedule, nowMs: Long, zone: ZoneId): ScheduleWindow? {
        val today = localDate(nowMs, zone) ?: return null
        // A window is at most one day long, so only a window from today or yesterday can be open.
        return listOf(today.minusDays(1), today)
            .mapNotNull { windowOn(schedule, it, zone) }
            .filter { it.contains(nowMs) }
            .maxByOrNull { it.startMs }
    }

    /** The first time after [nowMs] at which a window of [schedule] opens, or null when none opens. */
    fun nextStartAfter(schedule: Schedule, nowMs: Long, zone: ZoneId): Long? {
        val today = localDate(nowMs, zone) ?: return null
        for (offset in 0L..DAYS_AHEAD) {
            val window = windowOn(schedule, today.plusDays(offset), zone) ?: continue
            if (window.startMs > nowMs) return window.startMs
        }
        return null
    }

    /** The active windows of the enabled [schedules] at [nowMs], and the next change. */
    fun plan(schedules: List<Schedule>, nowMs: Long, zone: ZoneId): SchedulePlan {
        val enabled = schedules.filter { it.enabled }
        val active = enabled
            .mapNotNull { schedule -> activeAt(schedule, nowMs, zone)?.let { schedule to it } }
            .sortedWith(compareBy({ it.second.startMs }, { it.first.id }))
        val ends = active.map { it.second.endMs }
        val starts = enabled.mapNotNull { nextStartAfter(it, nowMs, zone) }
        return SchedulePlan(active, (ends + starts).minOrNull())
    }

    private fun localDate(nowMs: Long, zone: ZoneId): LocalDate? = try {
        Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    } catch (e: DateTimeException) {
        null
    }

    private fun epochMs(date: LocalDate, time: LocalTime, zone: ZoneId): Long? = try {
        // ZonedDateTime.of moves a time in a gap forward by the gap and takes the earlier offset in
        // an overlap, so the window follows local wall time.
        ZonedDateTime.of(date, time, zone).toInstant().toEpochMilli()
    } catch (e: DateTimeException) {
        null
    } catch (e: ArithmeticException) {
        null
    }

    /** A week and a day: enough to find the next window of any schedule. */
    private const val DAYS_AHEAD: Long = 8L
}
