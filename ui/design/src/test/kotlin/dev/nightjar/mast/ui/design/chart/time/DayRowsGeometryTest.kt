package dev.nightjar.mast.ui.design.chart.time

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Test

class DayRowsGeometryTest {
    private val zone = ZoneId.of("UTC")
    private val date = LocalDate.of(2026, 11, 30)
    private val start = dayStartMillis(date, zone)
    private val hour = 3_600_000L
    private val metrics = DayRowsMetrics(
        width = 340f, labelWidth = 40f, laneHeight = 6f, laneGap = 2f, rowGap = 6f, markRadius = 5f, minPiece = 3f,
    )

    private fun span(from: Int, to: Int, type: ChartNetworkType) =
        ChartSpan(start + from * hour, start + to * hour, SpanState.Known(type))

    private fun row(
        lanes: List<List<ChartSpan<ChartNetworkType>>>,
        marks: List<DayRowMark> = emptyList(),
        until: Long? = null,
        changes: List<Long> = emptyList(),
    ) = DayRow(date, "Mon 30", lanes, marks, changes, observedUntilMillis = until)

    @Test
    fun rowHeightIsTheLaneStackOrTheMarkRoom() {
        assertThat(dayRowHeight(2, metrics)).isEqualTo(14f)
        assertThat(dayRowHeight(1, metrics)).isEqualTo(10f)
        assertThat(dayRowHeight(0, metrics)).isEqualTo(10f)
    }

    @Test
    fun spansMapAcrossTheTrackAndTimeWithoutSpansIsHatched() {
        val data = DayRowsData(zone, listOf(row(listOf(listOf(span(0, 12, ChartNetworkType.FourG))))))
        val g = dayRowsGeometry(data, metrics, rtl = false)
        val lane = g.rows[0].lanes[0]
        assertThat(lane.fills).hasSize(1)
        assertThat(lane.fills[0].first.left).isWithin(0.01f).of(40f)
        assertThat(lane.fills[0].first.right).isWithin(0.01f).of(190f)
        assertThat(lane.hatch).hasSize(1)
        assertThat(lane.hatch[0].right).isWithin(0.01f).of(340f)
    }

    @Test
    fun rightToLeftMirrorsTheTrack() {
        val data = DayRowsData(zone, listOf(row(listOf(listOf(span(0, 12, ChartNetworkType.FourG))))))
        val g = dayRowsGeometry(data, metrics, rtl = true)
        val rect = g.rows[0].lanes[0].fills[0].first
        assertThat(rect.left).isWithin(0.01f).of(150f)
        assertThat(rect.right).isWithin(0.01f).of(300f)
    }

    @Test
    fun notEncryptedTimeMapsPerLaneStaysInsideTheObservedTimeAndAShortSpanStaysVisible() {
        val lanes = listOf(listOf(span(0, 24, ChartNetworkType.FourG)), listOf(span(0, 24, ChartNetworkType.FourG)))
        val row = DayRow(
            date, "Mon 30", lanes,
            observedUntilMillis = start + 18 * hour,
            notEncrypted = listOf(
                listOf((start + 6 * hour)..(start + 12 * hour), (start + 17 * hour)..(start + 20 * hour)),
                listOf((start + 9 * hour)..(start + 9 * hour + 30_000L)),
            ),
        )
        val g = dayRowsGeometry(DayRowsData(zone, listOf(row)), metrics, rtl = false)
        val first = g.rows[0].lanes[0].notEncrypted
        assertThat(first).hasSize(2)
        assertThat(first[0].left).isWithin(0.01f).of(115f)
        assertThat(first[0].right).isWithin(0.01f).of(190f)
        // Cut at the observed end (18:00).
        assertThat(first[1].right).isWithin(0.01f).of(265f)
        val second = g.rows[0].lanes[1].notEncrypted.single()
        assertThat(second.width).isAtLeast(3f)
        assertThat(second.top).isEqualTo(g.rows[0].lanes[1].top)
    }

    @Test
    fun aOneMinuteDropStaysVisible() {
        val drop = ChartSpan<ChartNetworkType>(
            start + 10 * hour, start + 10 * hour + 60_000L, SpanState.Known(ChartNetworkType.TwoG),
        )
        val all = listOf(span(0, 10, ChartNetworkType.FourG), drop, ChartSpan(drop.endMillis, start + 24 * hour, SpanState.Known(ChartNetworkType.FourG)))
        val g = dayRowsGeometry(DayRowsData(zone, listOf(row(listOf(all)))), metrics, rtl = false)
        val twoG = g.rows[0].lanes[0].fills.filter { it.second == ChartNetworkType.TwoG }
        assertThat(twoG).hasSize(1)
        assertThat(twoG[0].first.width).isAtLeast(3f)
    }

    @Test
    fun timeAfterNowIsAnEmptyTrackNotHatch() {
        val until = start + 6 * hour
        val data = DayRowsData(zone, listOf(row(listOf(listOf(span(0, 6, ChartNetworkType.FiveG))), until = until)))
        val g = dayRowsGeometry(data, metrics, rtl = false).rows[0]
        assertThat(g.laterToday).isNotNull()
        assertThat(g.laterToday!!.left).isWithin(0.01f).of(115f)
        assertThat(g.lanes[0].hatch).isEmpty()
    }

    @Test
    fun marksAndTicksOutsideTheDayAreDropped() {
        val marks = listOf(
            DayRowMark(start + 12 * hour, ChartMarkLevel.Bad),
            DayRowMark(start - 1, ChartMarkLevel.Warn),
            DayRowMark(start + 24 * hour, ChartMarkLevel.Warn),
        )
        val data = DayRowsData(zone, listOf(row(listOf(emptyList()), marks, changes = listOf(start + 6 * hour, start - hour))))
        val g = dayRowsGeometry(data, metrics, rtl = false).rows[0]
        assertThat(g.marks).hasSize(1)
        assertThat(g.marks[0].first.x).isWithin(0.01f).of(190f)
        assertThat(g.changeXs).hasSize(1)
    }

    @Test
    fun rowsStackWithTheRowGapAndTotalHeightMatches() {
        val r = row(listOf(listOf(span(0, 24, ChartNetworkType.FourG)), listOf(span(0, 24, ChartNetworkType.FiveG))))
        val g = dayRowsGeometry(DayRowsData(zone, listOf(r, r, r)), metrics, rtl = false)
        assertThat(g.rows.map { it.top }).containsExactly(0f, 20f, 40f).inOrder()
        assertThat(g.height).isEqualTo(54f)
    }

    @Test
    fun manySpansStayWithinOnePiecePerPixelColumn() {
        val spans = (0 until 1440).map { m ->
            ChartSpan(start + m * 60_000L, start + (m + 1) * 60_000L, SpanState.Known(if (m % 2 == 0) ChartNetworkType.FourG else ChartNetworkType.FiveG))
        }
        val g = dayRowsGeometry(DayRowsData(zone, listOf(row(listOf(spans)))), metrics, rtl = false)
        assertThat(g.rows[0].lanes[0].fills.size).isAtMost(300)
    }

    @Test
    fun noRowsGiveNoHeight() {
        assertThat(dayRowsGeometry(DayRowsData(zone, emptyList()), metrics, false).height).isEqualTo(0f)
    }
}
