package dev.nightjar.mast.ui.design.chart.time

import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import java.time.LocalDate
import java.time.ZoneId

/**
 * Fixture models that reproduce the design reference screens: Status, Status all clear, Timeline, Week,
 * Health, Protect and Tower. The design day is Saturday 21 November, now is 14:08.
 */
internal object TimeChartFixtures {
    val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    val today: LocalDate = LocalDate.of(2026, 11, 21)

    /** Epoch milliseconds of [hour]:[minute] on [date] in [zone]. */
    fun at(hour: Int, minute: Int, date: LocalDate = today): Long =
        date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    val now: Long = at(14, 8)

    fun <T> known(from: Long, to: Long, value: T) = ChartSpan(from, to, SpanState.Known(value))

    fun net(fromH: Int, fromM: Int, toH: Int, toM: Int, type: ChartNetworkType, date: LocalDate = today) =
        known(at(fromH, fromM, date), at(toH, toM, date), type)
}
