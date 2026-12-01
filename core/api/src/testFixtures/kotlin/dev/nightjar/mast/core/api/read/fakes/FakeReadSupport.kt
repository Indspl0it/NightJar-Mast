package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.TimeSpan
import java.time.LocalDate
import java.time.ZoneId

// Helpers that the read fakes share. They check their input in the same way as the read models,
// because the read models keep their own checks internal to the main source set.

/** Returns the span from the start of [from] to the start of the day after [to], in [zone]. */
internal fun daysSpan(from: LocalDate, to: LocalDate, zone: ZoneId): TimeSpan {
    val start = from.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = to.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return TimeSpan(start.coerceAtLeast(0), end.coerceAtLeast(start.coerceAtLeast(0)))
}

/** Returns the span of one [day] in [zone]. */
internal fun daySpan(day: LocalDate, zone: ZoneId): TimeSpan = daysSpan(day, day, zone)

/**
 * Returns the past part of [window] as one blind span, or an empty list when all of [window] is
 * still to come. A read with no data must show as blind, never as quiet. Future time is neither.
 */
internal fun pastAsBlind(window: TimeSpan, nowMs: Long): List<TimeSpan> {
    val end = nowMs.coerceIn(window.startMs, window.endMs)
    return if (end > window.startMs) listOf(TimeSpan(window.startMs, end)) else emptyList()
}

/** Throws when [spans] are not in time order or overlap. */
internal fun checkOrdered(spans: List<TimeSpan>, what: String) {
    spans.zipWithNext().forEach { (a, b) ->
        require(b.startMs >= a.endMs) { "$what must be in time order and must not overlap." }
    }
}

/**
 * Returns the parts of [spans] inside [window], sorted, with touching or overlapping spans merged.
 * Empty parts are dropped.
 */
internal fun clipAndMerge(spans: List<TimeSpan>, window: TimeSpan): List<TimeSpan> {
    val clipped = spans.mapNotNull { span ->
        val start = maxOf(span.startMs, window.startMs)
        val end = minOf(span.endMs, window.endMs)
        if (end > start) TimeSpan(start, end) else null
    }.sortedBy { it.startMs }
    val merged = ArrayList<TimeSpan>(clipped.size)
    for (span in clipped) {
        val last = merged.lastOrNull()
        if (last != null && span.startMs <= last.endMs) {
            merged[merged.size - 1] = TimeSpan(last.startMs, maxOf(last.endMs, span.endMs))
        } else {
            merged.add(span)
        }
    }
    return merged
}

/** Adds [a] and [b] and stops at [Long.MAX_VALUE] instead of wrapping. Both must be 0 or more. */
internal fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
