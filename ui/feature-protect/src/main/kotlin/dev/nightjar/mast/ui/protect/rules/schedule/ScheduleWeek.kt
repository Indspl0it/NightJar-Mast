package dev.nightjar.mast.ui.protect.rules.schedule

import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.time.LevelWindow
import dev.nightjar.mast.ui.design.chart.time.ProtectionLevel
import dev.nightjar.mast.ui.design.chart.time.ScheduleDay
import dev.nightjar.mast.ui.design.chart.time.ScheduleWeekData
import java.time.DayOfWeek
import java.util.Locale

/** The chart level of [this] level. The enum names stay; the screen words are Detect, Prevent and Lockdown. */
fun Level.toProtection(): ProtectionLevel = when (this) {
    Level.WATCH -> ProtectionLevel.Watch
    Level.GUARD -> ProtectionLevel.Guard
    Level.LOCKDOWN -> ProtectionLevel.Lockdown
}

/** [minute] after midnight as 24-hour "HH:mm". It never depends on the locale or the 12-hour setting. */
fun clockText(minute: Int): String {
    val wrapped = Math.floorMod(minute, MINUTES_PER_DAY)
    return String.format(Locale.ROOT, "%02d:%02d", wrapped / MINUTES_PER_HOUR, wrapped % MINUTES_PER_HOUR)
}

/** A window as "HH:mm–HH:mm" with an en dash, on the 24-hour clock. */
fun windowText(startMinute: Int, endMinute: Int): String = "${clockText(startMinute)}–${clockText(endMinute)}"

/**
 * The week for the level-by-day chart, Monday to Sunday.
 *
 * Each switched-on rule with a level gives one window on each of its days. A window that runs past
 * midnight starts on its own day and ends at the end of that row. The part after midnight is drawn on
 * the next day, so Sunday night continues on Monday. A rule that applies a set of shield values has
 * no level and is not drawn. A rule with a minute off the clock, or with the same start and end, is
 * not drawn. Where windows overlap, the stricter level is drawn on top, as the schedule trigger
 * applies the stricter value.
 *
 * @param defaultLevel The level where no window applies.
 * @param today The day with the now marker.
 * @param nowMinute The minute of the day for the marker, or null for none.
 * @param dayLabel The short label of a weekday, for example "Mon".
 */
fun scheduleWeek(
    rules: List<ScheduleRule>,
    defaultLevel: ProtectionLevel,
    today: DayOfWeek,
    nowMinute: Int?,
    dayLabel: (DayOfWeek) -> String,
): ScheduleWeekData {
    val byDay = DayOfWeek.entries.associateWith { mutableListOf<LevelWindow>() }
    for (rule in rules) {
        val level = rule.level?.toProtection() ?: continue
        if (!rule.enabled) continue
        val start = rule.startMinute
        val end = rule.endMinute
        if (start !in 0 until MINUTES_PER_DAY || end !in 0 until MINUTES_PER_DAY || start == end) continue
        for (day in rule.days) {
            if (end > start) {
                byDay.getValue(day) += LevelWindow(start, end, level)
            } else {
                byDay.getValue(day) += LevelWindow(start, MINUTES_PER_DAY, level)
                if (end > 0) byDay.getValue(day.plus(1)) += LevelWindow(0, end, level)
            }
        }
    }
    return ScheduleWeekData(
        days = DayOfWeek.entries.map { day ->
            ScheduleDay(
                label = dayLabel(day),
                windows = byDay.getValue(day).sortedBy { it.level.ordinal },
                today = day == today,
            )
        },
        defaultLevel = defaultLevel,
        nowMinute = nowMinute,
    )
}
