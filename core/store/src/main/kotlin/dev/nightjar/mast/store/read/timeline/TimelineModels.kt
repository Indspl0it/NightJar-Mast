package dev.nightjar.mast.store.read.timeline

import java.time.LocalDate

/**
 * A half-open time range from [startMs] (included) to [endMs] (not included), in UTC epoch
 * milliseconds.
 */
data class TimeRange(val startMs: Long, val endMs: Long) {
    init {
        require(endMs >= startMs) { "A range cannot end before it starts: $startMs to $endMs" }
    }

    val durationMs: Long get() = endMs - startMs
}

/**
 * One day of the fourteen-day strip of one SIM.
 *
 * @property day The day, in the device time zone.
 * @property worstVerdict The strongest current verdict of the incidents that opened on this day
 *   (see `Verdict` in the store API), or null when no incident opened.
 * @property incidentCount The number of incidents that opened on this day.
 * @property netTypeSeconds Seconds per network type key (for example `lte` or `nr`), from the
 *   minute rollups. Keys are in a stable order.
 * @property gapSeconds Seconds of the day when the app could not see the modem for this SIM. A day
 *   in the strip with gaps is not a safe day.
 * @property coveredSeconds Seconds of the day with data for this SIM (a network type span or a
 *   rollup minute) outside the monitoring gaps. Today counts only up to the time of the query.
 */
data class DayStripEntry(
    val day: LocalDate,
    val worstVerdict: Int?,
    val incidentCount: Int,
    val netTypeSeconds: Map<String, Long>,
    val gapSeconds: Long,
    val coveredSeconds: Long,
) {
    /**
     * True when the day has no data for this SIM. Such a day is never a clean day: no incident
     * only means that the app saw nothing.
     */
    val noData: Boolean get() = coveredSeconds <= 0L
}

/**
 * The fourteen-day strip of one SIM, oldest day first. The last day is today.
 *
 * @property truncated True when the strip reached a size limit (more than
 *   [TimelineRepository.MAX_INCIDENTS] incidents), so some incidents are not counted.
 */
data class FourteenDayStrip(val simId: Long, val days: List<DayStripEntry>, val truncated: Boolean = false)

/** Where a cell segment comes from. */
enum class CellSegmentSource {
    /** The dominant cell of minute rollups. */
    ROLLUP,

    /** The cell of a network type span, for the recent time that has no rollup yet. */
    SPAN,
}

/** A span of time when a SIM was served by one cell. */
data class CellSegment(val cellKey: String, val range: TimeRange, val source: CellSegmentSource)

/**
 * A span of time with one network type.
 *
 * @property netType The network type key, for example `lte`, `gsm` or `none`.
 * @property cipher `on`, `off`, `unknown` or null when not recorded.
 * @property open True when the span had not ended at the time of the query.
 */
data class NetTypeSpan(val netType: String, val range: TimeRange, val cipher: String?, val open: Boolean)

/** One incident on a lane or strip. */
data class IncidentMark(
    val incidentId: Long,
    val kind: String,
    val verdict: Int,
    val openedMs: Long,
    val closedMs: Long?,
)

/**
 * The lane of one SIM on one day.
 *
 * @property cells Cell segments in time order, with no overlap.
 * @property netTypes Network type spans in time order, clipped to the day.
 * @property incidents Incidents of this SIM that opened on the day, in time order.
 * @property quietPeriods Spans of at least two hours with data, no event and no change. The screen
 *   may compress them. Time with no data or inside a monitoring gap is never quiet.
 * @property droppedItems Segments and spans left out because the lane reached its size limit.
 */
data class SimLane(
    val simId: Long,
    val cells: List<CellSegment>,
    val netTypes: List<NetTypeSpan>,
    val incidents: List<IncidentMark>,
    val quietPeriods: List<TimeRange>,
    val droppedItems: Int = 0,
)

/**
 * The lanes of one day.
 *
 * @property lanes One lane per SIM, by SIM id.
 * @property deviceIncidents Incidents that opened on the day and name no SIM.
 * @property gaps Monitoring gaps of any SIM or of the device, clipped to the day, merged.
 * @property restartsMs Times of modem restarts on the day.
 */
data class DayLanes(
    val day: LocalDate,
    val range: TimeRange,
    val lanes: List<SimLane>,
    val deviceIncidents: List<IncidentMark>,
    val gaps: List<TimeRange>,
    val restartsMs: List<Long>,
)

/** The kinds of mark on the 24-hour strip. */
enum class EventMarkKind { INCIDENT, MODEM_RESTART }

/** One event mark on the 24-hour strip. [incident] is set only for [EventMarkKind.INCIDENT]. */
data class EventMark(val atMs: Long, val kind: EventMarkKind, val incident: IncidentMark? = null)

/**
 * The 24-hour status strip of one SIM.
 *
 * @property netTypes Network type spans in time order, clipped to the range.
 * @property marks Incident and modem restart marks in time order.
 * @property gaps Monitoring gaps of this SIM or the device, clipped and merged. What the app could
 *   not see.
 * @property spansDropped Network type spans left out because the strip reached
 *   [TimelineRepository.MAX_LANE_ITEMS].
 * @property truncated True when spans were left out or the incident limit was reached, so the
 *   strip does not show everything.
 */
data class StatusStrip(
    val simId: Long,
    val range: TimeRange,
    val netTypes: List<NetTypeSpan>,
    val marks: List<EventMark>,
    val gaps: List<TimeRange>,
    val spansDropped: Int = 0,
    val truncated: Boolean = false,
)
