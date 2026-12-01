package dev.nightjar.mast.ui.design.chart.incident

import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Design fixture models for the incident charts. All times are on one synthetic day in UTC,
 * so summaries and chart tests do not depend on the machine time zone.
 */
internal object IncidentChartFixtures {

    val zone: ZoneId = ZoneOffset.UTC

    /** Epoch milliseconds of [hour]:[minute]:[second] on the fixture day. */
    fun at(hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(2026, 11, 21, hour, minute, second).toInstant(ZoneOffset.UTC).toEpochMilli()

    fun <T> known(from: Long, to: Long, value: T): ChartSpan<T> = ChartSpan(from, to, SpanState.Known(value))

    fun <T> unknown(from: Long, to: Long): ChartSpan<T> = ChartSpan(from, to, SpanState.Unknown)
}
