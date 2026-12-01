package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.ReadLimits
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import nightjar.contract.v1.NetType

/**
 * An in-memory [RangeSummaryReader].
 *
 * A day that the fake does not hold is a day that was not monitored. The totals are the sums of
 * the day rows. The previous totals are the sums of the same number of days before the range, or
 * null when the fake holds none of those days. A bad day count throws at the call, before a flow
 * exists.
 */
public class FakeRangeSummaryReader(
    days: List<RangeDay> = emptyList(),
    blindMsPerDay: Map<LocalDate, Long> = emptyMap(),
) : RangeSummaryReader {
    private val state = MutableStateFlow(Data(toMap(days), blindMsPerDay))

    override fun summary(from: LocalDate, days: Int): Flow<RangeSummary> {
        require(days in 1..ReadLimits.MAX_DAYS) { "A range covers 1 to ${ReadLimits.MAX_DAYS} days: $days" }
        return state.map { data ->
            val rows = (0 until days).map { offset ->
                val day = from.plusDays(offset.toLong())
                data.days[day] ?: RangeDay(day, monitored = false)
            }
            val before = (1..days).map { offset -> from.minusDays(offset.toLong()) }
            val previous = if (before.any { it in data.days }) totalsOf(before, data) else null
            RangeSummary(from, rows, totalsOf(rows.map { it.day }, data), previous)
        }.distinctUntilChanged()
    }

    /** Adds [day], or replaces the stored row for the same day. */
    public fun setDay(day: RangeDay) {
        state.update { it.copy(days = it.days + (day.day to day)) }
    }

    private fun totalsOf(range: List<LocalDate>, data: Data): RangeTotals {
        val rows = range.mapNotNull { data.days[it] }
        val times = LinkedHashMap<NetType, Long>()
        rows.flatMap { it.timeOnNetwork }.forEach { item ->
            times[item.netType] = saturatingAdd(times[item.netType] ?: 0L, item.durationMs)
        }
        return RangeTotals(
            incidents = rows.sumOf { it.incidentCount },
            changes = rows.sumOf { it.changeCount },
            newCells = rows.sumOf { it.newCells },
            timeOnNetwork = times.map { (type, ms) -> NetTypeTime(type, ms) },
            blindMs = range.fold(0L) { sum, day -> saturatingAdd(sum, data.blindMsPerDay[day] ?: 0L) },
        )
    }

    private data class Data(val days: Map<LocalDate, RangeDay>, val blindMsPerDay: Map<LocalDate, Long>)

    public companion object {
        /** A reader seeded with 30 days that end on the seeded today. */
        public fun seeded(): FakeRangeSummaryReader = FakeRangeSummaryReader(
            days = ReadModelSeed.rangeDays(),
            blindMsPerDay = mapOf(DesignSeed.RESTART_DAY to 60_000L),
        )

        private fun toMap(days: List<RangeDay>): Map<LocalDate, RangeDay> {
            val map = days.associateBy { it.day }
            require(map.size == days.size) { "Each day appears once." }
            return map
        }
    }
}
