package dev.nightjar.mast.store.read.timeline

import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TimelineDao
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Query-ready read models for the timeline, week and status screens.
 *
 * - [fourteenDayStrip]: per day, the worst verdict, the incident count, seconds per network type and
 *   gap seconds of one SIM.
 * - [dayLanes]: per SIM, the cell segments, the network type spans, the incidents and the quiet
 *   periods of one day.
 * - [statusStrip24h]: the network type spans, event marks and gaps of the last 24 hours.
 *
 * Days are in the time zone that [zone] gives at the time of the query. Times after now are never
 * reported: an open span or gap ends at now. An incident that names
 * no SIM counts for every SIM. All results are bounded: a lane keeps at most [MAX_LANE_ITEMS]
 * segments and spans and counts the rest in [SimLane.droppedItems].
 */
class TimelineRepository(
    private val timeline: TimelineDao,
    private val samples: SampleDao,
    private val incidents: IncidentDao,
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId,
) {

    /** The fourteen days that end today, oldest first, for [simId]. */
    suspend fun fourteenDayStrip(simId: Long): FourteenDayStrip {
        val now = nowMs()
        val zoneId = zone()
        val today = LocalDate.ofInstant(Instant.ofEpochMilli(now), zoneId)
        val days = (STRIP_DAYS - 1 downTo 0).map { today.minusDays(it.toLong()) }
        val ranges = days.map { dayRange(it, zoneId) }
        val whole = TimeRange(ranges.first().startMs, ranges.last().endMs)
        val window = timeline.window(whole.startMs, whole.endMs)
        val rollups = samples.rollups(simId, whole.startMs, whole.endMs)
        val linked = incidentsOf(window.incidents)
        val simIncidents = linked.rows
            .filter { it.second.isEmpty() || simId in it.second }
            .map { it.first }
        val gaps = gapsFor(window.gaps, simId, now)
        // Time with data for this SIM: its network type spans (an open span ends at now) and its
        // rollup minutes.
        val dataRanges = Ranges.merge(
            window.spans[simId].orEmpty().mapNotNull { row ->
                val end = minOf(row.endMs ?: now, now)
                if (end > row.startMs) TimeRange(row.startMs, end) else null
            } + rollups.map { TimeRange(it.minuteMs, it.minuteMs + MINUTE_MS) },
        )
        val entries = days.mapIndexed { i, day ->
            val range = ranges[i]
            val opened = simIncidents.filter { it.openedMs >= range.startMs && it.openedMs < range.endMs }
            val dayRollups = rollups.filter { it.minuteMs >= range.startMs && it.minuteMs < range.endMs }
            val dayGaps = gaps.mapNotNull { Ranges.clip(it.startMs, it.endMs, range) }
            DayStripEntry(
                day = day,
                worstVerdict = opened.maxOfOrNull { it.verdict },
                incidentCount = opened.size,
                netTypeSeconds = sumNetTypeSeconds(dayRollups),
                gapSeconds = Ranges.totalMs(dayGaps) / MS_PER_SECOND,
                coveredSeconds = coveredMs(dataRanges, dayGaps, range, now) / MS_PER_SECOND,
            )
        }
        return FourteenDayStrip(simId, entries, truncated = linked.truncated)
    }

    /**
     * The lanes of [day]. [simIds] are the SIMs to show a lane for. A SIM that has spans or incidents
     * on the day gets a lane even when it is not in [simIds]. A day in the future has empty lanes.
     */
    suspend fun dayLanes(day: LocalDate, simIds: Set<Long>): DayLanes {
        val now = nowMs()
        val zoneId = zone()
        val full = dayRange(day, zoneId)
        if (full.startMs >= now) {
            return DayLanes(day, full, simIds.sorted().map { emptyLane(it) }, emptyList(), emptyList(), emptyList())
        }
        val range = TimeRange(full.startMs, minOf(full.endMs, now))
        val window = timeline.window(range.startMs, range.endMs)
        val linked = incidentsOf(window.incidents).rows
            .filter { (row, _) -> row.openedMs >= range.startMs && row.openedMs < range.endMs }
        val deviceIncidents = linked.filter { it.second.isEmpty() }.map { mark(it.first) }
        val restarts = window.restarts.map { it.tsMs }.filter { it >= range.startMs && it < range.endMs }.sorted()
        val allSims = (simIds + window.spans.keys + linked.flatMap { it.second }).toSortedSet()
        val lanes = allSims.map { sim ->
            val laneIncidents = linked.filter { sim in it.second }.map { mark(it.first) }
            lane(
                sim,
                range,
                window.spans[sim].orEmpty(),
                samples.rollups(sim, range.startMs, range.endMs),
                laneIncidents,
                deviceEventTimes = deviceIncidents.map { it.openedMs } + restarts,
                gaps = gapsFor(window.gaps, sim, now),
            )
        }
        val allGaps = Ranges.merge(
            window.gaps.mapNotNull { Ranges.clip(it.startMs, it.endMs ?: now, range) },
        )
        return DayLanes(day, range, lanes, deviceIncidents.sortedBy { it.openedMs }, allGaps, restarts)
    }

    /** The last 24 hours of [simId]. */
    suspend fun statusStrip24h(simId: Long): StatusStrip {
        val now = nowMs()
        val range = TimeRange(maxOf(0L, now - DAY_MS), maxOf(0L, now))
        val window = timeline.window(range.startMs, range.endMs)
        val (spans, spansDropped) = netTypeSpans(window.spans[simId].orEmpty(), range, now)
        val linked = incidentsOf(window.incidents)
        val incidentMarks = linked.rows
            .filter { (_, sims) -> sims.isEmpty() || simId in sims }
            .map { it.first }
            .filter { it.openedMs >= range.startMs && it.openedMs < range.endMs }
            .map { EventMark(it.openedMs, EventMarkKind.INCIDENT, mark(it)) }
        val restartMarks = window.restarts
            .filter { it.tsMs >= range.startMs && it.tsMs < range.endMs }
            .map { EventMark(it.tsMs, EventMarkKind.MODEM_RESTART) }
        val marks = (incidentMarks + restartMarks).sortedWith(compareBy({ it.atMs }, { it.kind.ordinal }))
        val gaps = gapsFor(window.gaps, simId, now).mapNotNull { Ranges.clip(it.startMs, it.endMs, range) }
        return StatusStrip(
            simId = simId,
            range = range,
            netTypes = spans,
            marks = marks,
            gaps = gaps,
            spansDropped = spansDropped,
            truncated = spansDropped > 0 || linked.truncated,
        )
    }

    // ---- Parts ---------------------------------------------------------------------------------

    private fun emptyLane(simId: Long) = SimLane(simId, emptyList(), emptyList(), emptyList(), emptyList())

    private fun lane(
        simId: Long,
        range: TimeRange,
        spanRows: List<NetTypeSpanRow>,
        rollups: List<CellSampleRollupRow>,
        laneIncidents: List<IncidentMark>,
        deviceEventTimes: List<Long>,
        gaps: List<TimeRange>,
    ): SimLane {
        val (spans, spansDropped) = netTypeSpans(spanRows, range, range.endMs)
        val (cells, cellsDropped) = cellSegments(rollups, spanRows, range)
        val changes = ArrayList<Long>()
        spans.forEach { changes += it.range.startMs; changes += it.range.endMs }
        cells.forEach { changes += it.range.startMs; changes += it.range.endMs }
        laneIncidents.forEach { changes += it.openedMs }
        changes += deviceEventTimes
        val covered = Ranges.merge(spans.map { it.range } + cells.map { it.range })
        val seen = Ranges.subtract(covered, Ranges.merge(gaps.mapNotNull { Ranges.clip(it.startMs, it.endMs, range) }))
        return SimLane(
            simId = simId,
            cells = cells,
            netTypes = spans,
            incidents = laneIncidents.sortedBy { it.openedMs },
            quietPeriods = quietPeriods(seen, changes),
            droppedItems = spansDropped + cellsDropped,
        )
    }

    /** Network type spans clipped to [range]; an open span ends at [openEndMs]. */
    private fun netTypeSpans(
        rows: List<NetTypeSpanRow>,
        range: TimeRange,
        openEndMs: Long,
    ): Pair<List<NetTypeSpan>, Int> {
        val spans = rows.sortedWith(compareBy({ it.startMs }, { it.id })).mapNotNull { row ->
            val end = row.endMs ?: openEndMs
            Ranges.clip(row.startMs, end, range)?.let { NetTypeSpan(row.netType, it, row.cipher, row.endMs == null) }
        }
        return bounded(spans)
    }

    /**
     * Cell segments: runs of consecutive rollup minutes with the same dominant cell, then the cells
     * of network type spans for the time after the last rollup minute. Neighbouring segments with the
     * same cell become one.
     */
    private fun cellSegments(
        rollups: List<CellSampleRollupRow>,
        spanRows: List<NetTypeSpanRow>,
        range: TimeRange,
    ): Pair<List<CellSegment>, Int> {
        val out = ArrayList<CellSegment>()
        var runCell: String? = null
        var runStart = 0L
        var runEnd = 0L
        fun flush() {
            val cell = runCell ?: return
            Ranges.clip(runStart, runEnd, range)?.let { out += CellSegment(cell, it, CellSegmentSource.ROLLUP) }
            runCell = null
        }
        for (row in rollups.sortedBy { it.minuteMs }) {
            val cell = row.cellKey
            if (cell == null) {
                flush()
                continue
            }
            if (cell == runCell && row.minuteMs == runEnd) {
                runEnd = row.minuteMs + MINUTE_MS
            } else {
                flush()
                runCell = cell
                runStart = row.minuteMs
                runEnd = row.minuteMs + MINUTE_MS
            }
        }
        flush()
        val rollupEnd = rollups.maxOfOrNull { it.minuteMs + MINUTE_MS } ?: range.startMs
        val recent = TimeRange(maxOf(range.startMs, minOf(rollupEnd, range.endMs)), range.endMs)
        for (row in spanRows.sortedWith(compareBy({ it.startMs }, { it.id }))) {
            val cell = row.cellKey ?: continue
            val clipped = Ranges.clip(row.startMs, row.endMs ?: range.endMs, recent) ?: continue
            val last = out.lastOrNull()
            if (last != null && last.cellKey == cell && last.range.endMs >= clipped.startMs) {
                val end = maxOf(last.range.endMs, clipped.endMs)
                out[out.lastIndex] = last.copy(range = TimeRange(last.range.startMs, end))
            } else if (last == null || clipped.startMs >= last.range.endMs) {
                out += CellSegment(cell, clipped, CellSegmentSource.SPAN)
            }
        }
        return bounded(out)
    }

    /** Pieces of [seen] of at least [QUIET_MS] with no change point inside. */
    private fun quietPeriods(seen: List<TimeRange>, changes: List<Long>): List<TimeRange> {
        val points = changes.sorted()
        val out = ArrayList<TimeRange>()
        for (range in seen) {
            var start = range.startMs
            for (p in points) {
                if (p <= range.startMs || p >= range.endMs) continue
                if (p - start >= QUIET_MS) out += TimeRange(start, p)
                start = maxOf(start, p)
            }
            if (range.endMs - start >= QUIET_MS) out += TimeRange(start, range.endMs)
        }
        return out
    }

    /** Incidents with their SIM ids, at most [MAX_INCIDENTS]. */
    private class LinkedIncidents(val rows: List<Pair<IncidentRow, Set<Long>>>, val truncated: Boolean)

    /**
     * The incidents of [rows], at most [MAX_INCIDENTS], each with its SIM ids.
     *
     * Follow-up: this asks [IncidentDao.simIds] once per incident, because the DAO has no query for
     * the SIM ids of many incidents at once. A batch query in the DAO would make this one query.
     */
    private suspend fun incidentsOf(rows: List<IncidentRow>): LinkedIncidents {
        val kept = rows.take(MAX_INCIDENTS)
        return LinkedIncidents(
            rows = kept.map { it to incidents.simIds(it.id).toSet() },
            truncated = rows.size > kept.size,
        )
    }

    /**
     * The seconds of [range] up to [now] that [dataRanges] cover outside [gaps]. [dataRanges] are
     * merged. [gaps] are clipped to the day.
     */
    private fun coveredMs(dataRanges: List<TimeRange>, gaps: List<TimeRange>, range: TimeRange, now: Long): Long {
        if (range.startMs >= now) return 0L
        val seenPart = TimeRange(range.startMs, minOf(range.endMs, now))
        val inDay = dataRanges.mapNotNull { Ranges.clip(it.startMs, it.endMs, seenPart) }
        return Ranges.totalMs(Ranges.subtract(inDay, Ranges.merge(gaps)))
    }

    /** Gaps of [simId] or of the device; an open gap ends at [now]. */
    private fun gapsFor(rows: List<MonitoringGapRow>, simId: Long, now: Long): List<TimeRange> =
        Ranges.merge(
            rows.filter { it.simId == null || it.simId == simId }.mapNotNull { row ->
                val end = row.endMs ?: now
                if (end > row.startMs) TimeRange(row.startMs, end) else null
            },
        )

    private fun mark(row: IncidentRow) = IncidentMark(row.id, row.kind, row.verdict, row.openedMs, row.closedMs)

    private fun <T> bounded(items: List<T>): Pair<List<T>, Int> =
        if (items.size <= MAX_LANE_ITEMS) items to 0 else items.take(MAX_LANE_ITEMS) to items.size - MAX_LANE_ITEMS

    companion object {
        const val STRIP_DAYS: Int = 14
        const val QUIET_MS: Long = 2L * 60 * 60 * 1000
        const val MAX_LANE_ITEMS: Int = 2_000
        const val MAX_INCIDENTS: Int = 1_000
        internal const val MINUTE_MS: Long = 60_000L
        internal const val DAY_MS: Long = 24L * 60 * 60 * 1000
        private const val MS_PER_SECOND: Long = 1_000L

        /** The day in [zoneId] as a half-open range. A day with a clock change is 23 or 25 hours. */
        fun dayRange(day: LocalDate, zoneId: ZoneId): TimeRange = TimeRange(
            day.atStartOfDay(zoneId).toInstant().toEpochMilli(),
            day.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli(),
        )

        /** Sums the `net_type_seconds` of [rollups]. Keys are sorted. Bad JSON adds nothing. */
        internal fun sumNetTypeSeconds(rollups: List<CellSampleRollupRow>): Map<String, Long> {
            val sums = sortedMapOf<String, Long>()
            for (row in rollups) {
                for ((key, seconds) in NetTypeSeconds.parse(row.netTypeSeconds)) {
                    sums[key] = (sums[key] ?: 0L) + seconds
                }
            }
            return LinkedHashMap(sums)
        }
    }
}
