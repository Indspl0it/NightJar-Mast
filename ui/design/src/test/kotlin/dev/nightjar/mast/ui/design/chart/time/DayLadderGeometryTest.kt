package dev.nightjar.mast.ui.design.chart.time

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Test

class DayLadderGeometryTest {
    private val zone = ZoneId.of("UTC")
    private val date = LocalDate.of(2026, 11, 30)
    private val start = dayStartMillis(date, zone)
    private val hour = 3_600_000L
    private val metrics = LadderMetrics(
        width = 296f, titleHeight = 20f, rowPitch = 14f, gridPadTop = 5f, gridPadBottom = 3f,
        simGap = 12f, minPiece = 3f, labelGap = 28f,
    )

    private fun span(from: Number, to: Number, type: ChartNetworkType) =
        ChartSpan(start + (from.toDouble() * hour).toLong(), start + (to.toDouble() * hour).toLong(), SpanState.Known(type))

    private fun data(sim: LadderSim, now: Long = start + 24 * hour) = DayLadderData(date, zone, now, listOf(sim))

    @Test
    fun theGridAlwaysHasFourRowsAndTheReferenceHeight() {
        val sim = LadderSim("SIM 1", listOf(span(0, 24, ChartNetworkType.FourG)))
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        assertThat(g.rows.map { it.first }).containsExactly(
            ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.ThreeG, ChartNetworkType.TwoG,
        ).inOrder()
        assertThat(g.rows.map { it.second }).containsExactly(32f, 46f, 60f, 74f).inOrder()
        assertThat(g.gridBottom - g.gridTop).isEqualTo(64f)
    }

    @Test
    fun aStepDrawsARiserToTheNewRowInTheNewColour() {
        val sim = LadderSim("SIM 1", listOf(span(0, 12, ChartNetworkType.FourG), span(12, 24, ChartNetworkType.FiveG)))
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        assertThat(g.risers).hasSize(1)
        assertThat(g.risers[0].x).isWithin(0.5f).of(148f)
        assertThat(g.risers[0].y1).isGreaterThan(g.risers[0].y2)
        assertThat(g.risers[0].to).isEqualTo(ChartNetworkType.FiveG)
    }

    @Test
    fun theNetworkNameSitsAtTheStartOfEachRunAndLabelsKeepTheirDistance() {
        val sim = LadderSim(
            "SIM 1",
            listOf(
                span(0, 6, ChartNetworkType.FourG), span(6, 6.1, ChartNetworkType.FiveG),
                span(6.1, 12, ChartNetworkType.FourG), span(12, 24, ChartNetworkType.FiveG),
            ),
        )
        val labels = dayLadderGeometry(data(sim), metrics).sims[0].labels
        assertThat(labels.first().second).isEqualTo(ChartNetworkType.FourG)
        for (i in 1 until labels.size) assertThat(labels[i].first - labels[i - 1].first).isAtLeast(28f)
    }

    @Test
    fun timeRunsLeftToRightAndNowIsNotMirrored() {
        val sim = LadderSim("SIM 1", listOf(span(0, 12, ChartNetworkType.FourG)))
        val g = dayLadderGeometry(data(sim, start + 12 * hour), metrics)
        assertThat(g.nowX).isWithin(0.01f).of(148f)
    }

    @Test
    fun unknownTimeIsHatchedAndBreaksTheRiser() {
        val sim = LadderSim(
            "SIM 1",
            listOf(span(0, 6, ChartNetworkType.FourG), span(12, 18, ChartNetworkType.FiveG)),
        )
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        assertThat(g.hatch).isNotEmpty()
        assertThat(g.risers).isEmpty()
    }

    @Test
    fun notEncryptedTimeSplitsTheLineIntoDashedPieces() {
        val sim = LadderSim(
            "SIM 1",
            listOf(span(0, 24, ChartNetworkType.FourG)),
            notEncrypted = listOf((start + 6 * hour)..(start + 12 * hour)),
        )
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        assertThat(g.segments.filter { it.dashed }).hasSize(1)
        assertThat(g.segments.filter { !it.dashed }).hasSize(2)
    }

    @Test
    fun aShortDropToTwoGStaysVisibleOnItsOwnRow() {
        val drop = ChartSpan<ChartNetworkType>(start + 10 * hour, start + 10 * hour + 60_000L, SpanState.Known(ChartNetworkType.TwoG))
        val sim = LadderSim(
            "SIM 1",
            listOf(span(0, 10, ChartNetworkType.FourG), drop, ChartSpan(drop.endMillis, start + 24 * hour, SpanState.Known(ChartNetworkType.FourG))),
        )
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        val twoG = g.segments.filter { it.type == ChartNetworkType.TwoG }
        assertThat(twoG).isNotEmpty()
        assertThat(twoG.maxOf { it.x2 - it.x1 }).isAtLeast(3f)
    }

    @Test
    fun marksSitOnTheLineOfTheirTime() {
        val sim = LadderSim(
            "SIM 1",
            listOf(span(0, 24, ChartNetworkType.FourG)),
            marks = listOf(LadderMark(start + 12 * hour, ChartMarkLevel.Bad, "Encryption off"), LadderMark(start - 1, ChartMarkLevel.Warn)),
            cellChanges = listOf(start + 3 * hour),
            nightJarChanges = listOf(start + 6 * hour),
        )
        val g = dayLadderGeometry(data(sim), metrics).sims[0]
        assertThat(g.marks).hasSize(1)
        assertThat(g.marks[0].at.y).isEqualTo(g.rows[1].second)
        assertThat(g.marks[0].label).isEqualTo("Encryption off")
        assertThat(g.cellDots).hasSize(1)
        assertThat(g.changeXs).hasSize(1)
    }

    @Test
    fun timeAfterNowIsNotDrawnAndNowGetsALine() {
        val now = start + 12 * hour
        val sim = LadderSim("SIM 1", listOf(span(0, 24, ChartNetworkType.FourG)))
        val g = dayLadderGeometry(data(sim, now), metrics)
        assertThat(g.nowX).isNotNull()
        assertThat(g.sims[0].segments.maxOf { it.x2 }).isAtMost(g.nowX!! + 0.5f)
        assertThat(dayLadderGeometry(data(sim, start + 48 * hour), metrics).nowX).isNull()
    }

    @Test
    fun simsStackWithTheGap() {
        val sim = LadderSim("SIM", listOf(span(0, 24, ChartNetworkType.FourG)))
        val g = dayLadderGeometry(DayLadderData(date, zone, start + 24 * hour, listOf(sim, sim)), metrics)
        assertThat(g.sims[1].top).isEqualTo(g.sims[0].bottom + 12f)
        assertThat(g.height).isEqualTo(g.sims[1].bottom)
    }

    @Test
    fun splitCoversTheWholeSpan() {
        val pieces = splitByRanges(0f, 100f, listOf(20f..40f, 90f..120f))
        assertThat(pieces.first().first).isEqualTo(0f)
        assertThat(pieces.last().second).isEqualTo(100f)
        assertThat(pieces.map { it.third }).containsExactly(false, true, false, true).inOrder()
        assertThat(splitByRanges(10f, 5f, emptyList())).isEmpty()
    }
}
