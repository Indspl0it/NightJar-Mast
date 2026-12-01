package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.WeekCounts
import dev.nightjar.mast.core.api.read.WeekDay
import dev.nightjar.mast.core.api.read.WeekSummary
import dev.nightjar.mast.core.api.read.WeekSummaryReader
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [WeekSummaryReader].
 *
 * A week with no stored summary emits 7 empty day rows, zero counts, no previous counts, no time on
 * any network type and no events. All of its past time (up to [nowMs], in [zone]) counts as blind,
 * so a screen never shows it as a quiet week. Time still to come is not blind. Weeks are stored by
 * their first day, which can be any day.
 */
public class FakeWeekSummaryReader(
    weeks: List<WeekSummary> = emptyList(),
    private val zone: ZoneId = ZoneOffset.UTC,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : WeekSummaryReader {
    private val state = MutableStateFlow(toMap(weeks))

    override fun week(weekStart: LocalDate): Flow<WeekSummary> =
        state.map { it[weekStart] ?: empty(weekStart) }.distinctUntilChanged()

    private fun empty(weekStart: LocalDate): WeekSummary {
        val window = daysSpan(weekStart, weekStart.plusDays(DAYS_PER_WEEK - 1), zone)
        return WeekSummary(
            weekStart = weekStart,
            days = (0L until DAYS_PER_WEEK).map { WeekDay(weekStart.plusDays(it), emptyList(), emptyList()) },
            counts = WeekCounts(attacksBlocked = 0, worthALook = 0, newTowers = 0),
            previousCounts = null,
            timeOnNetwork = emptyList(),
            events = emptyList(),
            blindMs = pastAsBlind(window, nowMs()).sumOf { it.durationMs },
        )
    }

    /** Adds one week, or replaces the stored week with the same first day. */
    public fun setWeek(week: WeekSummary) {
        state.update { it + (week.weekStart to week) }
    }

    /** Removes the week that starts on [weekStart]. Removing a week with no data changes nothing. */
    public fun removeWeek(weekStart: LocalDate) {
        state.update { it - weekStart }
    }

    public companion object {
        /** A reader seeded with the design week of 15 to 21 November and the week before it. */
        public fun seeded(): FakeWeekSummaryReader = FakeWeekSummaryReader(
            weeks = listOf(DesignSeed.week(DesignSeed.PREVIOUS_WEEK_START), DesignSeed.week(DesignSeed.WEEK_START)),
            zone = DesignSeed.ZONE,
            nowMs = { DesignSeed.NOW_MS },
        )

        private fun toMap(weeks: List<WeekSummary>): Map<LocalDate, WeekSummary> {
            val map = weeks.associateBy { it.weekStart }
            require(map.size == weeks.size) { "Each week appears once." }
            return map
        }

        private const val DAYS_PER_WEEK: Long = 7
    }
}
