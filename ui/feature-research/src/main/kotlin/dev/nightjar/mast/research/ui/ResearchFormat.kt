package dev.nightjar.mast.research.ui

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Text formats of the Research screens. All times are 24-hour. Every format is fixed, so tests are exact. */
object ResearchFormat {
    private const val KB = 1_000.0
    private const val MB = 1_000_000.0
    private const val GB = 1_000_000_000.0

    /** "840 B", "12 kB", "4.2 MB", "1.3 GB". A negative size reads as 0 B. */
    fun bytes(size: Long): String {
        val value = size.coerceAtLeast(0L).toDouble()
        return when {
            value < KB -> "${value.toLong()} B"
            value < MB -> String.format(Locale.ROOT, "%.0f kB", value / KB)
            value < GB -> String.format(Locale.ROOT, "%.1f MB", value / MB)
            else -> String.format(Locale.ROOT, "%.1f GB", value / GB)
        }
    }

    /** The size in whole megabytes for a figure tile: 0 up to 0.5 MB, never a negative number. */
    fun megabytes(size: Long): String = String.format(Locale.ROOT, "%.0f", size.coerceAtLeast(0L) / MB)

    /** "14:02". */
    fun clock(ms: Long, zone: ZoneId): String = format(ms, zone, CLOCK)

    /** "14:02:41". */
    fun clockSeconds(ms: Long, zone: ZoneId): String = format(ms, zone, CLOCK_SECONDS)

    /** "14:01:54.2": time with one decimal of a second, for log lines. */
    fun clockTenths(ms: Long, zone: ZoneId): String = format(ms, zone, CLOCK_TENTHS)

    /** "30 Nov 14:02". */
    fun dayAndClock(ms: Long, zone: ZoneId): String = format(ms, zone, DAY_CLOCK)

    /** "Sun 16:30". */
    fun weekdayAndClock(ms: Long, zone: ZoneId): String = format(ms, zone, WEEKDAY_CLOCK)

    /** "30 Nov". */
    fun day(ms: Long, zone: ZoneId): String = format(ms, zone, DAY)

    private fun format(ms: Long, zone: ZoneId, formatter: DateTimeFormatter): String =
        runCatching { formatter.withZone(zone).format(Instant.ofEpochMilli(ms)) }.getOrDefault("")

    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
    private val CLOCK_SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH)
    private val CLOCK_TENTHS = DateTimeFormatter.ofPattern("HH:mm:ss.S", Locale.ENGLISH)
    private val DAY_CLOCK = DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.ENGLISH)
    private val WEEKDAY_CLOCK = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)
    private val DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH)
}
