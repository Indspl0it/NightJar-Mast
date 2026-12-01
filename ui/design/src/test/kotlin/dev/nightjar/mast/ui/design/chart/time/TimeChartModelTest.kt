package dev.nightjar.mast.ui.design.chart.time

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.TimeScale
import dev.nightjar.mast.ui.design.chart.core.spansFromRollups
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.at
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.known
import dev.nightjar.mast.ui.design.chart.time.TimeChartFixtures.net
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Data preparation of the time charts: windows, unknown time, day lists, shares, marks and edge cases. */
class TimeChartModelTest {
    private fun <T> unknown(from: Long, to: Long) = ChartSpan<T>(from, to, SpanState.Unknown)

    // Pixel column merge.

    private fun <T> flapping(count: Int, a: T, b: T): List<ChartSpan<T>> =
        (0 until count).map { i -> known(i.toLong(), i + 1L, if (i % 2 == 0) a else b) }

    @Test
    fun mergeGivesAtMostOnePiecePerPixelColumn() {
        val spans = flapping(1_440, "a", "b")
        val pieces = mergeToPixelColumns(spans, TimeScale(0L, 1_440L, 0f, 100f))
        assertThat(pieces.size).isAtMost(100)
        // The pieces cover the lane from edge to edge without gaps or overlaps.
        assertThat(pieces.first().left).isEqualTo(0f)
        assertThat(pieces.last().right).isEqualTo(100f)
        pieces.zipWithNext().forEach { (p, q) -> assertThat(q.left).isEqualTo(p.right) }
    }

    @Test
    fun unknownTimeWinsItsPixelColumn() {
        // 10 px for 1,000 ms: column 0 holds 99 ms of "a" and 1 ms of unknown.
        val spans = listOf(known(0L, 99L, "a"), unknown<String>(99L, 100L), known(100L, 1_000L, "a"))
        val pieces = mergeToPixelColumns(spans, TimeScale(0L, 1_000L, 0f, 10f))
        assertThat(pieces).containsExactly(
            PixelSpan(0f, 1f, SpanState.Unknown),
            PixelSpan(1f, 10f, SpanState.Known("a")),
        ).inOrder()
    }

    @Test
    fun aMixedColumnTakesTheStateWithTheMostTime() {
        val spans = listOf(known(0L, 70L, "a"), known(70L, 100L, "b"), known(100L, 130L, "a"), known(130L, 200L, "b"))
        val pieces = mergeToPixelColumns(spans, TimeScale(0L, 200L, 0f, 2f))
        assertThat(pieces).containsExactly(
            PixelSpan(0f, 1f, SpanState.Known("a")),
            PixelSpan(1f, 2f, SpanState.Known("b")),
        ).inOrder()
    }

    @Test
    fun wideSpansKeepTheirOwnPiecesAndGapsStayGaps() {
        val spans = listOf(known(0L, 50L, "a"), known(50L, 100L, "b"), known(200L, 300L, "a"))
        val pieces = mergeToPixelColumns(spans, TimeScale(0L, 300L, 0f, 300f))
        assertThat(pieces).containsExactly(
            PixelSpan(0f, 50f, SpanState.Known("a")),
            PixelSpan(50f, 100f, SpanState.Known("b")),
            PixelSpan(200f, 300f, SpanState.Known("a")),
        ).inOrder()
    }

    @Test
    fun mergeWorksOnARightToLeftScale() {
        val spans = listOf(known(0L, 50L, "a"), known(50L, 100L, "b"))
        val pieces = mergeToPixelColumns(spans, TimeScale(0L, 100L, 100f, 0f))
        // Time runs from right to left, so the later span comes first on screen.
        assertThat(pieces).containsExactly(
            PixelSpan(0f, 50f, SpanState.Known("b")),
            PixelSpan(50f, 100f, SpanState.Known("a")),
        ).inOrder()
    }

    @Test
    fun mergeEdgeCases() {
        val scale = TimeScale(0L, 100L, 0f, 100f)
        assertThat(mergeToPixelColumns(emptyList<ChartSpan<String>>(), scale)).isEmpty()
        // Empty spans draw nothing. An empty window maps every instant to one point.
        assertThat(mergeToPixelColumns(listOf(known(10L, 10L, "a")), scale)).isEmpty()
        assertThat(mergeToPixelColumns(listOf(known(0L, 100L, "a")), TimeScale(5L, 5L, 0f, 100f))).isEmpty()
        // Positions far outside the canvas are held, so the loop stays short.
        val far = mergeToPixelColumns(listOf(known(Long.MIN_VALUE / 2, Long.MAX_VALUE / 2, "a")), scale)
        assertThat(far).hasSize(1)
        assertThat(far.single().state).isEqualTo(SpanState.Known("a"))
    }

    @Test
    fun widenedRunsKeepAShortOlderTypeVisible() {
        // One 2G minute inside a 5G day: the merged column is 5G, the widened run still shows the 2G.
        val spans = listOf(
            net(0, 0, 12, 0, ChartNetworkType.FiveG),
            net(12, 0, 12, 1, ChartNetworkType.TwoG),
            net(12, 1, 23, 59, ChartNetworkType.FiveG),
        )
        val scale = TimeScale(at(0, 0), at(23, 59), 0f, 100f)
        val merged = mergeToPixelColumns(spans, scale)
        assertThat(merged.none { it.state == SpanState.Known(ChartNetworkType.TwoG) }).isTrue()
        val runs = widenedRuns(spans, scale, 4f, 0f, 100f) { it.isOlder() }
        assertThat(runs).hasSize(1)
        assertThat(runs.single().right - runs.single().left).isAtLeast(4f)
        assertThat(runs.single().state).isEqualTo(SpanState.Known(ChartNetworkType.TwoG))
    }

    @Test
    fun widenedRunsOfAFlappingDayAreBounded() {
        val spans = flapping(1_440, ChartNetworkType.FiveG, ChartNetworkType.TwoG)
        val runs = widenedRuns(spans, TimeScale(0L, 1_440L, 0f, 100f), 4f, 0f, 100f) { it.isOlder() }
        // Overlapping widened runs join, so a flapping day gives one 2G run, not 720.
        assertThat(runs).containsExactly(PixelSpan(0f, 100f, SpanState.Known(ChartNetworkType.TwoG)))
        // Runs stay inside the plot, also at its edges.
        val edge = widenedRuns(listOf(known(0L, 1L, "x")), TimeScale(0L, 1_000L, 0f, 100f), 4f, 0f, 100f) { true }
        assertThat(edge).containsExactly(PixelSpan(0f, 4f, SpanState.Known("x")))
    }

    // Windows and unknown time.

    @Test
    fun fitToWindowFillsEveryGapWithUnknown() {
        val spans = listOf(known(10L, 20L, "a"), known(30L, 40L, "a"))
        assertThat(fitToWindow(spans, 0L, 50L)).containsExactly(
            unknown<String>(0L, 10L),
            known(10L, 20L, "a"),
            unknown<String>(20L, 30L),
            known(30L, 40L, "a"),
            unknown<String>(40L, 50L),
        ).inOrder()
    }

    @Test
    fun fitToWindowClipsCutsOverlapsAndJoins() {
        val spans = listOf(known(-5L, 12L, "a"), known(10L, 20L, "a"), known(15L, 60L, "b"))
        assertThat(fitToWindow(spans, 0L, 50L)).containsExactly(known(0L, 20L, "a"), known(20L, 50L, "b")).inOrder()
    }

    @Test
    fun fitToWindowEdgeCases() {
        assertThat(fitToWindow(emptyList<ChartSpan<String>>(), 0L, 10L)).containsExactly(unknown<String>(0L, 10L))
        assertThat(fitToWindow(listOf(known(0L, 10L, "a")), 5L, 5L)).isEmpty()
        assertThat(fitToWindow(listOf(known(20L, 30L, "a")), 0L, 10L)).containsExactly(unknown<String>(0L, 10L))
        // An unknown span at the edge joins the filled gap instead of making two unknown spans.
        assertThat(fitToWindow(listOf(unknown<String>(5L, 8L)), 0L, 10L)).containsExactly(unknown<String>(0L, 10L))
        assertThrows(IllegalArgumentException::class.java) { fitToWindow(emptyList<ChartSpan<String>>(), 10L, 0L) }
    }

    @Test
    fun clipSpansKeepsGapsAsGaps() {
        val spans = listOf(known(30L, 40L, "a"), known(0L, 10L, "a"), known(5L, 12L, "a"), known(12L, 15L, "a"))
        assertThat(clipSpans(spans, 2L, 35L)).containsExactly(known(2L, 15L, "a"), known(30L, 35L, "a")).inOrder()
        assertThat(clipSpans(listOf(known(0L, 10L, "a")), 20L, 30L)).isEmpty()
    }

    @Test
    fun aDayWithADaylightSavingChangeKeepsItsTrueLength() {
        val berlin = ZoneId.of("Europe/Berlin")
        val shortDay = LocalDate.of(2026, 3, 29)
        assertThat(dayEndMillis(shortDay, berlin) - dayStartMillis(shortDay, berlin)).isEqualTo(23 * HOUR_MILLIS)
        val longDay = LocalDate.of(2026, 10, 25)
        assertThat(dayEndMillis(longDay, berlin) - dayStartMillis(longDay, berlin)).isEqualTo(25 * HOUR_MILLIS)
    }

    @Test
    fun dominantTypePrefersMostTimeThenTheNewerType() {
        val spans = listOf(net(0, 0, 1, 0, ChartNetworkType.FourG), net(1, 0, 2, 0, ChartNetworkType.FiveG))
        assertThat(dominantNetworkType(spans)).isEqualTo(ChartNetworkType.FiveG)
        assertThat(dominantNetworkType(listOf(net(0, 0, 3, 0, ChartNetworkType.TwoG)) + spans)).isEqualTo(
            ChartNetworkType.TwoG,
        )
        assertThat(dominantNetworkType(listOf(unknown<ChartNetworkType>(0L, 10L)))).isNull()
        assertThat(dominantNetworkType(emptyList())).isNull()
    }

    @Test
    fun saturatingAddNeverOverflows() {
        assertThat(saturatingAdd(Long.MAX_VALUE - 1, 5L)).isEqualTo(Long.MAX_VALUE)
        assertThat(saturatingAdd(2L, 3L)).isEqualTo(5L)
    }

    @Test
    fun oneDayOfMinuteRollupsBecomesAFewSpans() {
        // 1 440 one-minute rollups, as the charts receive them, run-length encode to 3 spans.
        val start = at(0, 0)
        val states = List(1_440) { i ->
            if (i in 842 until 845) SpanState.Known(ChartNetworkType.TwoG) else SpanState.Known(ChartNetworkType.FiveG)
        }
        val spans = spansFromRollups(start, MINUTE_MILLIS, states)
        assertThat(spans).hasSize(3)
        assertThat(spans.map { it.state }).containsExactly(
            SpanState.Known(ChartNetworkType.FiveG),
            SpanState.Known(ChartNetworkType.TwoG),
            SpanState.Known(ChartNetworkType.FiveG),
        ).inOrder()
    }

    @Test
    fun atLeastWideWidensAndStaysInside() {
        val r = atLeastWide(androidx.compose.ui.geometry.Rect(10f, 0f, 11f, 4f), 6f, 0f, 100f)
        assertThat(r.width).isWithin(1e-4f).of(6f)
        assertThat(r.center.x).isWithin(1e-4f).of(10.5f)
        val edge = atLeastWide(androidx.compose.ui.geometry.Rect(99f, 0f, 100f, 4f), 6f, 0f, 100f)
        assertThat(edge.right).isWithin(1e-4f).of(100f)
        val tiny = atLeastWide(androidx.compose.ui.geometry.Rect(1f, 0f, 2f, 4f), 6f, 0f, 3f)
        assertThat(tiny.width).isWithin(1e-4f).of(3f)
    }
}
