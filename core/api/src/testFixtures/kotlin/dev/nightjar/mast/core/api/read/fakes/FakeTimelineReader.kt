package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.read.TimelineReader
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [TimelineReader].
 *
 * A day with no stored timeline emits a timeline with no tracks and no events, and the past part of
 * the day (up to [nowMs], in [zone]) is one blind span, so a screen never shows it as quiet. A day
 * that is still to come has no blind span. [marks] comes from
 * the stored days: a day is monitored when its timeline has a network type segment or an event,
 * and its verdict is the strongest incident verdict of the day. A day that is not monitored has
 * no verdict, so a day with no data never shows as a safe day. A bad day range throws at the
 * call, before a flow exists.
 */
public class FakeTimelineReader(
    days: List<TimelineDay> = emptyList(),
    private val zone: ZoneId = ZoneOffset.UTC,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : TimelineReader {
    private val state = MutableStateFlow(toMap(days))

    override fun day(day: LocalDate): Flow<TimelineDay> =
        state.map { it[day] ?: noData(day) }.distinctUntilChanged()

    override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> {
        ReadLimits.days(from, to)
        return state.map { map ->
            generateSequence(from) { it.plusDays(1) }
                .takeWhile { !it.isAfter(to) }
                .map { day -> markOf(day, map[day]) }
                .toList()
        }.distinctUntilChanged()
    }

    private fun noData(day: LocalDate): TimelineDay =
        TimelineDay(day, emptyList(), emptyList(), blindSpans = pastAsBlind(daySpan(day, zone), nowMs()))

    /** Adds the timeline of one day, or replaces the stored timeline of that day. */
    public fun setDay(day: TimelineDay) {
        state.update { it + (day.day to day) }
    }

    /** Removes the timeline of [day]. Removing a day with no timeline changes nothing. */
    public fun removeDay(day: LocalDate) {
        state.update { it - day }
    }

    public companion object {
        /** A reader seeded with the design timelines from [DesignSeed.STRIP_START] to [DesignSeed.TODAY]. */
        public fun seeded(): FakeTimelineReader = FakeTimelineReader(
            generateSequence(DesignSeed.STRIP_START) { it.plusDays(1) }
                .takeWhile { !it.isAfter(DesignSeed.TODAY) }
                .map { DesignSeed.timelineDay(it) }
                .toList(),
            zone = DesignSeed.ZONE,
            nowMs = { DesignSeed.NOW_MS },
        )

        private fun toMap(days: List<TimelineDay>): Map<LocalDate, TimelineDay> {
            val map = days.associateBy { it.day }
            require(map.size == days.size) { "Each day appears once." }
            return map
        }

        private fun markOf(day: LocalDate, timeline: TimelineDay?): DayMark {
            if (timeline == null) return DayMark(day, verdict = null, monitored = false)
            val monitored = timeline.tracks.any { it.segments.isNotEmpty() } || timeline.events.isNotEmpty()
            if (!monitored) return DayMark(day, verdict = null, monitored = false)
            val verdict = timeline.events
                .filter { it.kind == TimelineEventKind.INCIDENT }
                .mapNotNull { it.verdict }
                .maxByOrNull(Verdict::code)
            return DayMark(day, verdict = verdict, monitored = true)
        }
    }
}
