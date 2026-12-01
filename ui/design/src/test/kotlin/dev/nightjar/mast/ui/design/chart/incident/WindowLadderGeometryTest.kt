package dev.nightjar.mast.ui.design.chart.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.KitChartFixtures
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import org.junit.Test

class WindowLadderGeometryTest {
    private val m = WindowLadderMetrics(width = 328f, labelColumn = 26f, top = 4f, rowPitch = 20f)

    @Test
    fun alwaysHasFourRowsFromFiveGToTwoG() {
        val g = windowLadderGeometry(KitChartFixtures.windowLadder, m)
        assertThat(g.rows.map { it.first }).containsExactly(
            ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.ThreeG, ChartNetworkType.TwoG,
        ).inOrder()
        assertThat(g.rows[0].second).isEqualTo(14f)
        assertThat(g.bottom).isEqualTo(84f)
    }

    @Test
    fun hasFiveTimeGuidesAcrossTheWindow() {
        val g = windowLadderGeometry(KitChartFixtures.windowLadder, m)
        assertThat(g.tickXs).hasSize(WINDOW_LADDER_TICKS)
        assertThat(g.tickXs.first()).isEqualTo(26f)
        assertThat(g.tickXs.last()).isEqualTo(328f)
    }

    @Test
    fun theNotEncryptedStretchDrawsDashedOnTheTwoGRow() {
        val g = windowLadderGeometry(KitChartFixtures.windowLadder, m)
        val dashed = g.segments.filter { it.dashed }
        assertThat(dashed).isNotEmpty()
        assertThat(dashed.all { it.type == ChartNetworkType.TwoG }).isTrue()
        assertThat(g.segments.any { !it.dashed && it.type == ChartNetworkType.FiveG }).isTrue()
    }

    @Test
    fun aWidenedShortDropKeepsItsDashesWhenNotEncrypted() {
        // 10 s of 2G in a 24 h window is far below 3 px, so it is widened; it must stay dashed.
        val start = 0L
        val day = 24 * 3_600_000L
        val dropStart = 12 * 3_600_000L
        val dropEnd = dropStart + 10_000L
        val data = WindowLadderData(
            startMillis = start,
            endMillis = day,
            zone = java.time.ZoneOffset.UTC,
            spans = listOf(
                dev.nightjar.mast.ui.design.chart.core.ChartSpan(start, dropStart, dev.nightjar.mast.ui.design.chart.core.SpanState.Known(ChartNetworkType.FourG)),
                dev.nightjar.mast.ui.design.chart.core.ChartSpan(dropStart, dropEnd, dev.nightjar.mast.ui.design.chart.core.SpanState.Known(ChartNetworkType.TwoG)),
                dev.nightjar.mast.ui.design.chart.core.ChartSpan(dropEnd, day, dev.nightjar.mast.ui.design.chart.core.SpanState.Known(ChartNetworkType.FourG)),
            ),
            // 3 min each side is about 0.6 px: narrower than the 3 px widened run, so splitting the run by the
            // range would leave solid ends. The whole run must be dashed.
            notEncrypted = listOf((dropStart - 180_000L)..(dropEnd + 180_000L)),
        )
        val g = windowLadderGeometry(data, m)
        val twoG = g.segments.filter { it.type == ChartNetworkType.TwoG }
        assertThat(twoG).isNotEmpty()
        assertThat(twoG.all { it.dashed }).isTrue()
    }

    @Test
    fun risersJoinTheRowsAndTheMarkSitsOnTheTwoGRow() {
        val g = windowLadderGeometry(KitChartFixtures.windowLadder, m)
        assertThat(g.risers).hasSize(2)
        assertThat(g.markAt!!.y).isEqualTo(g.rows[3].second)
        assertThat(g.changeX).isNotNull()
    }

    @Test
    fun aPhoneWithNoSpansDrawsHatchAndNoSegments() {
        val data = KitChartFixtures.windowLadder.copy(spans = emptyList(), notEncrypted = emptyList(), mark = null, change = null)
        val g = windowLadderGeometry(data, m)
        assertThat(g.segments).isEmpty()
        assertThat(g.hatch).isNotEmpty()
        assertThat(g.markAt).isNull()
    }
}

class MessageSequenceGeometryTest {
    private val m = SequenceMetrics(328f, 56f, 34f, 36f, 72f, 80f)

    @Test
    fun oneArrowPerMessagePointingTheRightWay() {
        val data = KitChartFixtures.messageSequence
        val g = messageSequenceGeometry(data, m, 25f)
        assertThat(g.arrows).hasSize(data.messages.size)
        assertThat(g.arrows[0].toX).isGreaterThan(g.arrows[0].fromX)
        assertThat(g.arrows[1].toX).isLessThan(g.arrows[1].fromX)
        assertThat(g.arrows[1].rowTop - g.arrows[0].rowTop).isEqualTo(36f)
        assertThat(g.arrows[0].y).isEqualTo(34f + 25f)
        assertThat(g.arrows[2].flagged).isTrue()
    }
}
