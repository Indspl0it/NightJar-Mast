package dev.nightjar.mast.store.read.range

import dev.nightjar.mast.core.api.model.detection.AlertLayer
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.layer
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.TimelineDao
import dev.nightjar.mast.store.api.TimelineWindow
import dev.nightjar.mast.store.read.timeline.Ranges
import dev.nightjar.mast.store.read.timeline.TimeRange
import dev.nightjar.mast.store.repo.RoomSampleStore
import java.time.LocalDate
import java.time.ZoneId
import nightjar.contract.v1.NetType

/**
 * The summary of a run of days, for the Timeline 7-day and 30-day ranges and the Status "last 7
 * days" block. Read only.
 *
 * It reads once for the range and the same number of days before it, then builds each day:
 * - **monitored**: the app has data for some time of the day (a network-type span, up to now) that
 *   no monitoring gap covers. An incident that started on the day also proves monitoring.
 * - **verdict and incident count**: the incidents that started on the day, the strongest verdict.
 * - **changes**: the changes that NightJar made and that took effect: a journal transaction that
 *   started on the day and that is committed or was reverted later. Research writes are left out
 *   (they are not features).
 * - **new cells**: the cells whose first sighting is on the day.
 * - **time on network**: the time of the network-type spans on the day, one entry for each SIM
 *   slot and network type. The time of two SIMs is never added into one number. A SIM that is in no
 *   slot now has a null slot, and such SIMs share one entry for each type. A "no service" span is
 *   not a network.
 * - **blind time**: the time of the range that a monitoring gap covers, each moment once.
 *
 * The totals of the range are the sums of its days. [RangeSummary.previous] has the totals of the
 * same number of days before the range, or null when the app has no data for any of them.
 *
 * Days are in the time zone that [zone] gives at the time of the query. Time after now is never
 * counted: an open span or gap ends at now.
 */
class RangeSummaryQuery(
    private val timeline: TimelineDao,
    private val cells: CellDao,
    private val journal: JournalDao,
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId,
    /** The slot of the SIM with the `sims` row id, or null when it is in no slot now. */
    private val slotOf: suspend (simId: Long) -> SimSlot? = { null },
) {

    /**
     * The summary of [days] days from [from].
     *
     * @throws IllegalArgumentException when [days] is less than 1 or more than [ReadLimits.MAX_DAYS].
     */
    suspend fun summary(from: LocalDate, days: Int): RangeSummary {
        require(days >= 1 && days <= ReadLimits.MAX_DAYS) {
            "A range covers 1 to ${ReadLimits.MAX_DAYS} days: $days"
        }
        val zoneId = zone()
        val now = nowMs()
        val first = from.minusDays(days.toLong())
        val dayStarts = LongArray(2 * days + 1) { i ->
            first.plusDays(i.toLong()).atStartOfDay(zoneId).toInstant().toEpochMilli()
        }
        val wholeStart = dayStarts.first()
        val wholeEnd = dayStarts.last()

        val window = timeline.window(wholeStart, wholeEnd)
        val journalRows = journal.begunBetween(wholeStart, wholeEnd, MAX_CHANGES)
            .filter { it.isChange() }
        val newCells = cells.cellsSeenSince(wholeStart)
            .filter { it.firstSeenMs >= wholeStart && it.firstSeenMs < wholeEnd }

        val covered = coveredRanges(window, now)
        val gaps = Ranges.merge(window.gaps.mapNotNull { it.toRange(now) })

        val changesByDay = IntArray(2 * days)
        for (row in journalRows) changesByDay[dayIndex(dayStarts, row.begunMs)]++
        val newCellsByDay = IntArray(2 * days)
        for (cell in newCells) newCellsByDay[dayIndex(dayStarts, cell.firstSeenMs)]++

        val incidentsByDay = Array(2 * days) { ArrayList<Int>() }
        for (incident in window.incidents) {
            if (incident.openedMs < wholeStart || incident.openedMs >= wholeEnd) continue
            incidentsByDay[dayIndex(dayStarts, incident.openedMs)].add(incident.verdict)
        }

        val slots = window.spans.keys.associateWith { slotOf(it) }
        val netTimes = networkTimes(window, slots, dayStarts, now)

        val rangeDays = (0 until 2 * days).map { i ->
            val range = TimeRange(dayStarts[i], dayStarts[i + 1])
            val verdicts = incidentsByDay[i]
            // Only alerts count (the same layer rule as the list chips and the shell badge). An Info
            // incident proves monitoring but is a quiet row: it is not in the count or the day verdict.
            val alerts = verdicts.mapNotNull { Verdict.fromCode(it) }.filter { it.layer == AlertLayer.ALERT }
            val verdict = alerts.maxByOrNull { it.code }
            val seen = range.startMs < now &&
                Ranges.totalMs(covered.mapNotNull { Ranges.clip(it.startMs, it.endMs, range) }) > 0
            RangeDay(
                day = first.plusDays(i.toLong()),
                monitored = seen || verdicts.isNotEmpty(),
                verdict = verdict,
                incidentCount = alerts.size,
                changeCount = changesByDay[i],
                newCells = newCellsByDay[i],
                timeOnNetwork = netTimes[i].map { (key, ms) -> NetTypeTime(key.second, ms, key.first) },
            )
        }
        val previousDays = rangeDays.subList(0, days)
        val currentDays = rangeDays.subList(days, 2 * days)
        return RangeSummary(
            from = from,
            days = currentDays,
            totals = totals(currentDays, blindMs(gaps, dayStarts[days], dayStarts[2 * days], now)),
            previous = if (previousDays.any { it.monitored }) {
                totals(previousDays, blindMs(gaps, dayStarts[0], dayStarts[days], now))
            } else {
                null
            },
        )
    }

    private fun totals(days: List<RangeDay>, blindMs: Long): RangeTotals {
        val bySimAndType = LinkedHashMap<Pair<SimSlot?, NetType>, Long>()
        for (day in days) {
            for (t in day.timeOnNetwork) {
                val key = t.sim to t.netType
                bySimAndType[key] = (bySimAndType[key] ?: 0L) + t.durationMs
            }
        }
        return RangeTotals(
            incidents = days.sumOf { it.incidentCount },
            changes = days.sumOf { it.changeCount },
            newCells = days.sumOf { it.newCells },
            timeOnNetwork = bySimAndType.entries.sortedWith(ORDER).map { NetTypeTime(it.key.second, it.value, it.key.first) },
            blindMs = blindMs,
        )
    }

    /** The part of the merged [gaps] inside `[fromMs, toMs)` and before [now], in milliseconds. */
    private fun blindMs(gaps: List<TimeRange>, fromMs: Long, toMs: Long, now: Long): Long {
        val end = minOf(toMs, now)
        if (end <= fromMs) return 0L
        val within = TimeRange(fromMs, end)
        return Ranges.totalMs(gaps.mapNotNull { Ranges.clip(it.startMs, it.endMs, within) })
    }

    /**
     * The time with data that no gap covers, for all SIMs: a SIM's spans (an open span ends at now)
     * minus the gaps of that SIM and the gaps of the whole device.
     */
    private fun coveredRanges(window: TimelineWindow, now: Long): List<TimeRange> {
        val out = ArrayList<TimeRange>()
        for ((simId, spans) in window.spans) {
            val data = Ranges.merge(spans.mapNotNull { it.toRange(now) })
            val cuts = Ranges.merge(
                window.gaps.filter { it.simId == null || it.simId == simId }.mapNotNull { it.toRange(now) },
            )
            out += Ranges.subtract(data, cuts)
        }
        return Ranges.merge(out)
    }

    /**
     * The time on each network type of each SIM slot for each of the days, by the order of
     * [dayStarts]. A span is clipped to each day that it touches. [slots] names the slot of each SIM.
     */
    private fun networkTimes(
        window: TimelineWindow,
        slots: Map<Long, SimSlot?>,
        dayStarts: LongArray,
        now: Long,
    ): List<Map<Pair<SimSlot?, NetType>, Long>> {
        val dayCount = dayStarts.size - 1
        val result = List(dayCount) { LinkedHashMap<Pair<SimSlot?, NetType>, Long>() }
        for ((simId, spans) in window.spans) {
            val slot = slots[simId]
            for (span in spans) {
                val netType = RoomSampleStore.netTypeOf(span.netType, span.nrState) ?: continue
                val range = span.toRange(now) ?: continue
                var i = dayIndexOrNull(dayStarts, range.startMs) ?: if (range.startMs < dayStarts.first()) 0 else continue
                while (i < dayCount && dayStarts[i] < range.endMs) {
                    val clipped = Ranges.clip(range.startMs, range.endMs, TimeRange(dayStarts[i], dayStarts[i + 1]))
                    if (clipped != null && clipped.durationMs > 0) {
                        val key = slot to netType
                        result[i][key] = (result[i][key] ?: 0L) + clipped.durationMs
                    }
                    i++
                }
            }
        }
        return result.map { byKey -> byKey.entries.sortedWith(ORDER).associate { it.key to it.value } }
    }

    private fun NetTypeSpanRow.toRange(now: Long): TimeRange? {
        val end = minOf(endMs ?: now, now)
        return if (end > startMs) TimeRange(startMs, end) else null
    }

    private fun MonitoringGapRow.toRange(now: Long): TimeRange? {
        val end = minOf(endMs ?: now, now)
        return if (end > startMs) TimeRange(startMs, end) else null
    }

    private fun JournalRow.isChange(): Boolean =
        (state == JournalState.COMMITTED.key || state == JournalState.REVERTED.key) && trigger != TRIGGER_RESEARCH

    /** The index of the day of [tsMs]. [tsMs] is inside `[dayStarts.first(), dayStarts.last())`. */
    private fun dayIndex(dayStarts: LongArray, tsMs: Long): Int =
        dayIndexOrNull(dayStarts, tsMs) ?: error("A time outside the range: $tsMs")

    /** The index of the day of [tsMs], or null when [tsMs] is outside the days. */
    private fun dayIndexOrNull(dayStarts: LongArray, tsMs: Long): Int? {
        if (tsMs < dayStarts.first() || tsMs >= dayStarts.last()) return null
        var low = 0
        var high = dayStarts.size - 2
        while (low < high) {
            val mid = (low + high + 1) ushr 1
            if (dayStarts[mid] <= tsMs) low = mid else high = mid - 1
        }
        return low
    }

    companion object {
        /** The most journal rows one range reads. */
        const val MAX_CHANGES: Int = 50_000

        private const val TRIGGER_RESEARCH: String = "research"

        /** SIM slot first (a SIM with no slot last), then network type. */
        private val ORDER: Comparator<Map.Entry<Pair<SimSlot?, NetType>, Long>> =
            compareBy({ it.key.first?.index ?: Int.MAX_VALUE }, { it.key.second.ordinal })
    }
}
