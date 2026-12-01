package dev.nightjar.mast.baseline.stats

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * The position of one instant in the weekly bins, in the local time zone.
 *
 * @property week The week number since the epoch. Weeks start on Monday at 00:00 local time.
 * @property weekday The day of the week, 0 for Monday to 6 for Sunday.
 * @property hour The local hour, 0 to 23.
 */
internal data class BinPosition(val week: Long, val weekday: Int, val hour: Int) {
    /** The weekday and hour bin, 0 to 167. */
    val weekdayHourBin: Int get() = weekday * BinCalendar.HOURS_PER_DAY + hour

    /** The bin of this position for [binning]. */
    fun binFor(binning: MetricBinning): Int = when (binning) {
        MetricBinning.WEEKDAY_HOUR -> weekdayHourBin
        MetricBinning.WEEK -> 0
    }

    /** The day number since the epoch week start: week x 7 + weekday. */
    val dayKey: Long get() = week * BinCalendar.DAYS_PER_WEEK + weekday
}

/**
 * Maps instants to weekday and hour bins in a local time zone.
 *
 * Bins use local wall-clock time, so a day of the week means the same hours for the user in any
 * zone. At a DST change a repeated local hour maps to one bin, and a skipped local hour has no
 * data. Every function here takes plain values and never throws for an instant inside the
 * supported range.
 */
internal object BinCalendar {
    const val HOURS_PER_DAY: Int = 24
    const val DAYS_PER_WEEK: Int = 7
    const val WEEKDAY_HOUR_BINS: Int = HOURS_PER_DAY * DAYS_PER_WEEK
    const val MINUTE_MS: Long = 60_000L
    const val HOUR_MS: Long = 3_600_000L
    const val DAY_MS: Long = 86_400_000L
    const val WEEK_MS: Long = DAY_MS * DAYS_PER_WEEK

    /** The epoch day 0 (1970-01-01) is a Thursday. Adding 3 makes weeks start on Monday. */
    private const val EPOCH_MONDAY_SHIFT: Long = 3L

    /** Returns the bin position of [epochMs] in [zone]. */
    fun position(epochMs: Long, zone: ZoneId): BinPosition {
        val local = Instant.ofEpochMilli(epochMs).atZone(zone)
        val epochDay = local.toLocalDate().toEpochDay()
        val week = Math.floorDiv(epochDay + EPOCH_MONDAY_SHIFT, DAYS_PER_WEEK.toLong())
        return BinPosition(week, local.dayOfWeek.value - 1, local.hour)
    }

    /**
     * Returns the first instant after [epochMs] at which the bin changes for [binning]: the next
     * local hour start, or the next local Monday 00:00. The result is always greater than
     * [epochMs].
     */
    fun nextBoundary(epochMs: Long, zone: ZoneId, binning: MetricBinning): Long {
        val local = Instant.ofEpochMilli(epochMs).atZone(zone)
        val next: ZonedDateTime = when (binning) {
            MetricBinning.WEEKDAY_HOUR -> local.truncatedTo(ChronoUnit.HOURS).plusHours(1)
            MetricBinning.WEEK ->
                local.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay(zone)
        }
        val nextMs = next.toInstant().toEpochMilli()
        // A zone rule can in theory give a boundary that does not move forward. Then step by the
        // nominal period, so that a caller loop always ends.
        return if (nextMs > epochMs) nextMs else epochMs + binning.periodMs
    }

    /** Returns the instant of Monday 00:00 local time at the start of [week]. */
    fun weekStartMs(week: Long, zone: ZoneId): Long {
        val epochDay = week * DAYS_PER_WEEK - EPOCH_MONDAY_SHIFT
        return java.time.LocalDate.ofEpochDay(epochDay).atStartOfDay(zone).toInstant().toEpochMilli()
    }
}
