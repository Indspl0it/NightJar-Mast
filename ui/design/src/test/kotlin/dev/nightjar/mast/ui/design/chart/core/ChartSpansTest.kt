package dev.nightjar.mast.ui.design.chart.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** Rollups become a few spans, gaps become unknown spans, and long lines shrink without a shape change. */
class ChartSpansTest {

    private val fiveG = SpanState.Known(ChartNetworkType.FiveG)
    private val twoG = SpanState.Known(ChartNetworkType.TwoG)
    private val unknown = SpanState.Unknown

    @Test
    fun aFullDayOfMinuteRollupsBecomesOneSpanPerRun() {
        // 1 440 one-minute rollups: 5G, a 2G drop from 14:02 to 14:05, an unknown minute, then 5G.
        val states = List(1_440) { minute ->
            when (minute) {
                in 842 until 845 -> twoG
                900 -> unknown
                else -> fiveG
            }
        }
        val spans = spansFromRollups(startMillis = 0L, stepMillis = MINUTE, states = states)
        assertThat(spans).containsExactly(
            ChartSpan(0L, 842 * MINUTE, fiveG),
            ChartSpan(842 * MINUTE, 845 * MINUTE, twoG),
            ChartSpan(845 * MINUTE, 900 * MINUTE, fiveG),
            ChartSpan(900 * MINUTE, 901 * MINUTE, unknown),
            ChartSpan(901 * MINUTE, 1_440 * MINUTE, fiveG),
        ).inOrder()
    }

    @Test
    fun noRollupsGiveNoSpans() {
        assertThat(spansFromRollups<ChartNetworkType>(0L, MINUTE, emptyList())).isEmpty()
    }

    @Test
    fun rollupsRejectAZeroStep() {
        assertThrows(IllegalArgumentException::class.java) { spansFromRollups(0L, 0L, listOf(fiveG)) }
    }

    @Test
    fun aGapLongerThanTheToleranceBecomesAnUnknownSpan() {
        val spans = coalesceSpans(
            listOf(ChartSpan(0L, 10 * MINUTE, fiveG), ChartSpan(20 * MINUTE, 30 * MINUTE, fiveG)),
            maxGapMillis = MINUTE,
        )
        assertThat(spans).containsExactly(
            ChartSpan(0L, 10 * MINUTE, fiveG),
            ChartSpan(10 * MINUTE, 20 * MINUTE, unknown),
            ChartSpan(20 * MINUTE, 30 * MINUTE, fiveG),
        ).inOrder()
    }

    @Test
    fun aShortGapIsClosedAndEqualNeighboursJoin() {
        val spans = coalesceSpans(
            listOf(ChartSpan(0L, 10 * MINUTE, fiveG), ChartSpan(10 * MINUTE + 30_000L, 30 * MINUTE, fiveG)),
            maxGapMillis = MINUTE,
        )
        assertThat(spans).containsExactly(ChartSpan(0L, 30 * MINUTE, fiveG))
    }

    @Test
    fun spansAreSortedAndOverlapsAreCut() {
        val spans = coalesceSpans(
            listOf(
                ChartSpan(10 * MINUTE, 20 * MINUTE, twoG),
                ChartSpan(0L, 12 * MINUTE, fiveG),
                ChartSpan(14 * MINUTE, 16 * MINUTE, fiveG),
            ),
        )
        assertThat(spans).containsExactly(
            ChartSpan(0L, 12 * MINUTE, fiveG),
            ChartSpan(12 * MINUTE, 20 * MINUTE, twoG),
        ).inOrder()
    }

    @Test
    fun anUnknownGapJoinsAnUnknownSpanNextToIt() {
        val spans = coalesceSpans(
            listOf(ChartSpan(0L, 10 * MINUTE, fiveG), ChartSpan(15 * MINUTE, 20 * MINUTE, unknown)),
        )
        assertThat(spans).containsExactly(
            ChartSpan(0L, 10 * MINUTE, fiveG),
            ChartSpan(10 * MINUTE, 20 * MINUTE, unknown),
        ).inOrder()
    }

    @Test
    fun aSpanMustNotEndBeforeItStarts() {
        assertThrows(IllegalArgumentException::class.java) { ChartSpan(10L, 5L, fiveG) }
    }

    @Test
    fun decimationKeepsFirstMinMaxAndLastInEachPixelColumn() {
        // Ten points in column 0, then one point in column 1.
        val x = floatArrayOf(0f, 0.1f, 0.2f, 0.3f, 0.4f, 0.5f, 0.6f, 0.7f, 0.8f, 0.9f, 1.0f)
        val y = floatArrayOf(5f, 6f, 1f, 7f, 9f, 4f, 3f, 8f, 2f, 5.5f, 4f)
        val out = decimateByColumn(PixelPolyline(x, y))
        assertThat(out.x.toList()).containsExactly(0f, 0.2f, 0.4f, 0.9f, 1.0f).inOrder()
        assertThat(out.y.toList()).containsExactly(5f, 1f, 9f, 5.5f, 4f).inOrder()
    }

    @Test
    fun decimationKeepsSparseLinesUnchanged() {
        val line = PixelPolyline(floatArrayOf(0f, 10f, 20f), floatArrayOf(1f, 2f, 3f))
        val out = decimateByColumn(line)
        assertThat(out.x.toList()).isEqualTo(line.x.toList())
        assertThat(out.y.toList()).isEqualTo(line.y.toList())
    }

    @Test
    fun aDayLineShrinksToAtMostFourPointsPerColumn() {
        // 1 440 points over a 360 px wide chart.
        val x = FloatArray(1_440) { it * 360f / 1_440f }
        val y = FloatArray(1_440) { (it % 7).toFloat() }
        val out = decimateByColumn(PixelPolyline(x, y))
        assertThat(out.size).isAtMost(360 * 4)
        assertThat(out.x.first()).isEqualTo(0f)
        assertThat(out.x.last()).isEqualTo(x.last())
        assertThat(out.y.max()).isEqualTo(6f)
        assertThat(out.y.min()).isEqualTo(0f)
    }

    @Test
    fun aPolylineNeedsMatchingArrays() {
        assertThrows(IllegalArgumentException::class.java) { PixelPolyline(floatArrayOf(0f), floatArrayOf()) }
    }

    private companion object {
        const val MINUTE = 60_000L
    }
}
