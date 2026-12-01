package dev.nightjar.mast.ui.design.chart.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.AxisTick
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.TimeScale
import dev.nightjar.mast.ui.design.chart.incident.IncidentChartFixtures.at
import dev.nightjar.mast.ui.design.chart.incident.IncidentChartFixtures.known
import dev.nightjar.mast.ui.design.chart.incident.IncidentChartFixtures.zone
import org.junit.Assert.assertThrows
import org.junit.Test

/** Data rules of the incident charts: span clean-up, input checks and axis helpers. */
class IncidentChartDataTest {

    // Span clean-up.

    @Test
    fun normalizeFillsGapsBeforeBetweenAndAfterWithUnknown() {
        val spans = listOf(known(at(14, 1), at(14, 2), "a"), known(at(14, 4), at(14, 5), "b"))
        val out = normalizeSpans(spans, at(14, 0), at(14, 6))
        assertThat(out).containsExactly(
            ChartSpan<String>(at(14, 0), at(14, 1), SpanState.Unknown),
            known(at(14, 1), at(14, 2), "a"),
            ChartSpan<String>(at(14, 2), at(14, 4), SpanState.Unknown),
            known(at(14, 4), at(14, 5), "b"),
            ChartSpan<String>(at(14, 5), at(14, 6), SpanState.Unknown),
        ).inOrder()
    }

    @Test
    fun normalizeClipsToTheWindowAndDropsSpansOutsideIt() {
        val spans = listOf(known(at(13, 0), at(14, 3), "a"), known(at(15, 0), at(16, 0), "b"))
        assertThat(normalizeSpans(spans, at(14, 0), at(14, 6))).containsExactly(
            known(at(14, 0), at(14, 3), "a"),
            ChartSpan<String>(at(14, 3), at(14, 6), SpanState.Unknown),
        ).inOrder()
    }

    @Test
    fun normalizeSortsCutsOverlapsAndJoinsEqualNeighbours() {
        val spans = listOf(
            known(at(14, 3), at(14, 6), "b"),
            known(at(14, 0), at(14, 2), "a"),
            known(at(14, 1), at(14, 3), "a"),
        )
        assertThat(normalizeSpans(spans, at(14, 0), at(14, 6))).containsExactly(
            known(at(14, 0), at(14, 3), "a"),
            known(at(14, 3), at(14, 6), "b"),
        ).inOrder()
    }

    @Test
    fun normalizeOfNothingIsOneUnknownSpan() {
        assertThat(normalizeSpans(emptyList<ChartSpan<String>>(), at(14, 0), at(14, 6)))
            .containsExactly(ChartSpan<String>(at(14, 0), at(14, 6), SpanState.Unknown))
    }

    @Test
    fun normalizeOfAnEmptyWindowIsEmptyAndABackwardWindowIsRejected() {
        assertThat(normalizeSpans(listOf(known(at(14, 0), at(14, 1), "a")), at(14, 0), at(14, 0))).isEmpty()
        assertThrows(IllegalArgumentException::class.java) {
            normalizeSpans(emptyList<ChartSpan<String>>(), at(14, 1), at(14, 0))
        }
    }

    // Input checks.

    @Test
    fun aBackwardTimeWindowIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { TimeWindow(at(14, 1), at(14, 0)) }
    }

    // Axis helpers.

    @Test
    fun adaptiveTicksUseTwoMinutesWhenTheyFitAndLongerStepsWhenNot() {
        val wide = TimeScale(at(13, 58), at(14, 8), 0f, 1000f)
        val two = adaptiveTimeTicks(wide, zone, 2, 50f) { it.toString() }
        assertThat(two).hasSize(6)
        val narrow = TimeScale(at(13, 58), at(14, 8), 0f, 100f)
        val longer = adaptiveTimeTicks(narrow, zone, 2, 50f) { it.toString() }
        assertThat(longer.size).isLessThan(3)
    }

    @Test
    fun adaptiveTicksOfAnEmptyWindowAreEmpty() {
        val scale = TimeScale(at(14, 0), at(14, 0), 0f, 100f)
        assertThat(adaptiveTimeTicks(scale, zone, 2, 10f) { it.toString() }).isEmpty()
    }

    @Test
    fun focusTickIsTheNearestTickWithinHalfAGap() {
        val scale = TimeScale(at(14, 0), at(14, 10), 0f, 100f)
        val ticks = listOf(AxisTick(0f, "14:00"), AxisTick(20f, "14:02"), AxisTick(40f, "14:04"))
        assertThat(focusTickIndex(ticks, scale, at(14, 2))).isEqualTo(1)
        assertThat(focusTickIndex(ticks, scale, null)).isEqualTo(-1)
        assertThat(focusTickIndex(ticks, scale, at(15, 0))).isEqualTo(-1)
        assertThat(focusTickIndex(emptyList(), scale, at(14, 2))).isEqualTo(-1)
        // 14:09 is far from every tick.
        assertThat(focusTickIndex(ticks, scale, at(14, 9))).isEqualTo(-1)
    }
}
