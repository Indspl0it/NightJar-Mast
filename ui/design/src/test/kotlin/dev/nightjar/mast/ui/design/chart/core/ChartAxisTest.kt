package dev.nightjar.mast.ui.design.chart.core

import com.google.common.truth.Truth.assertThat
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertThrows
import org.junit.Test

/** Time and value axes place their ticks on round values, and labels never leave the chart. */
class ChartAxisTest {

    private val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    private val day: LocalDate = LocalDate.of(2026, 3, 17)

    private fun millis(hour: Int, minute: Int = 0): Long =
        LocalDateTime.of(day, LocalTime.of(hour, minute)).atZone(zone).toInstant().toEpochMilli()

    private val dayStart = millis(0)
    private val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

    @Test
    fun dayAxisHasTicksEverySixHoursWithBothEnds() {
        val scale = TimeScale(dayStart, dayEnd, rangeStart = 0f, rangeEnd = 240f)
        val ticks = timeTicks(scale, Duration.ofHours(6), zone, AxisLabels.hour(Locale.ENGLISH))
        assertThat(ticks.map { it.label }).containsExactly("00", "06", "12", "18", "00").inOrder()
        assertThat(ticks.map { it.position }).containsExactly(0f, 60f, 120f, 180f, 240f).inOrder()
    }

    @Test
    fun incidentAxisHasTicksOnEvenMinutes() {
        // Window 14:01 to 14:07: ticks at 14:02, 14:04, 14:06.
        val scale = TimeScale(millis(14, 1), millis(14, 7), rangeStart = 0f, rangeEnd = 360f)
        val ticks = timeTicks(scale, Duration.ofMinutes(2), zone, AxisLabels.clock(Locale.ENGLISH))
        assertThat(ticks.map { it.label }).containsExactly("14:02", "14:04", "14:06").inOrder()
        assertThat(ticks.first().position).isWithin(TOLERANCE).of(60f)
        assertThat(ticks.last().position).isWithin(TOLERANCE).of(300f)
    }

    @Test
    fun radioAxisHasTicksEveryTwentyMinutes() {
        val scale = TimeScale(millis(13, 5), millis(14, 5), rangeStart = 0f, rangeEnd = 120f)
        val ticks = timeTicks(scale, Duration.ofMinutes(20), zone, AxisLabels.clock(Locale.ENGLISH))
        assertThat(ticks.map { it.label }).containsExactly("13:20", "13:40", "14:00").inOrder()
    }

    @Test
    fun timeTicksRejectAZeroStep() {
        val scale = TimeScale(dayStart, dayEnd, rangeStart = 0f, rangeEnd = 240f)
        assertThrows(IllegalArgumentException::class.java) {
            timeTicks(scale, Duration.ZERO, zone, AxisLabels.hour(Locale.ENGLISH))
        }
    }

    @Test
    fun nowTickReplacesTicksThatAreTooClose() {
        // Day axis 00/06/12/18/24 on 240 px. "now" at 14:02 is at about 140 px.
        val ticks = listOf(
            AxisTick(0f, "00"),
            AxisTick(60f, "06"),
            AxisTick(120f, "12"),
            AxisTick(180f, "18"),
            AxisTick(240f, "24"),
        )
        val result = withNowTick(ticks, AxisTick(140f, "now"), minGap = 24f)
        assertThat(result.map { it.label }).containsExactly("00", "06", "now", "18", "24").inOrder()
    }

    @Test
    fun nowTickKeepsTicksThatAreFarEnough() {
        val ticks = listOf(AxisTick(0f, "00"), AxisTick(120f, "12"), AxisTick(240f, "24"))
        val result = withNowTick(ticks, AxisTick(180f, "now"), minGap = 24f)
        assertThat(result.map { it.label }).containsExactly("00", "12", "now", "24").inOrder()
    }

    @Test
    fun valueTicksMapAndLabelEachTick() {
        val scale = LinearScale(domainStart = 0.0, domainEnd = 10.0, rangeStart = 100f, rangeEnd = 0f)
        val ticks = valueTicks(scale, target = 2) { it.toInt().toString() }
        assertThat(ticks).containsExactly(
            AxisTick(100f, "0"),
            AxisTick(50f, "5"),
            AxisTick(0f, "10"),
        ).inOrder()
    }

    @Test
    fun labelsCentreOnTheirTick() {
        assertThat(labelLeft(center = 100f, labelWidth = 20f, chartWidth = 300f)).isEqualTo(90f)
    }

    @Test
    fun firstAndLastLabelsStayInsideTheChart() {
        assertThat(labelLeft(center = 0f, labelWidth = 20f, chartWidth = 300f)).isEqualTo(0f)
        assertThat(labelLeft(center = 300f, labelWidth = 20f, chartWidth = 300f)).isEqualTo(280f)
    }

    @Test
    fun aLabelWiderThanTheChartStartsAtTheLeftEdge() {
        assertThat(labelLeft(center = 10f, labelWidth = 50f, chartWidth = 30f)).isEqualTo(0f)
    }

    private companion object {
        const val TOLERANCE = 1e-2f
    }
}
