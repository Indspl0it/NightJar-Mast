package dev.nightjar.mast.ui.design.chart.radio

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import org.junit.Test

class SignalBarsGeometryTest {
    private fun sample(dbm: Int?, net: ChartNetworkType? = ChartNetworkType.FourG) = SignalBarSample(dbm, net)

    @Test
    fun fractionUsesTheFixedScale() {
        assertThat(signalBarFraction(-44)).isEqualTo(1f)
        assertThat(signalBarFraction(-20)).isEqualTo(1f)
        assertThat(signalBarFraction(-140)).isEqualTo(SIGNAL_BAR_MIN_FRACTION)
        assertThat(signalBarFraction(-170)).isEqualTo(SIGNAL_BAR_MIN_FRACTION)
        assertThat(signalBarFraction(-92)).isWithin(1e-4f).of(0.5f)
    }

    @Test
    fun oneBarPerMinuteWhenThereIsRoom() {
        val data = SignalBarsData(List(60) { sample(-90) })
        val g = signalBarsGeometry(data, width = 300f, height = 40f, gap = 2f, minBarWidth = 1f)
        assertThat(g.bars).hasSize(60)
        assertThat(g.bars.last().latest).isTrue()
        assertThat(g.bars.count { it.latest }).isEqualTo(1)
        assertThat(g.bars.last().rect.right).isWithin(0.01f).of(300f)
        assertThat(g.unknownRuns).isEmpty()
    }

    @Test
    fun neverMoreThanOneBarPerPixelColumn() {
        val data = SignalBarsData(List(600) { sample(-100 + it % 7) })
        val g = signalBarsGeometry(data, width = 100f, height = 40f, gap = 0f, minBarWidth = 1f)
        assertThat(g.bars.size).isAtMost(100)
    }

    @Test
    fun aSharedColumnTakesTheStrongestReading() {
        val data = SignalBarsData(listOf(sample(-130), sample(-60, ChartNetworkType.ThreeG)))
        val g = signalBarsGeometry(data, width = 1f, height = 10f, gap = 0f, minBarWidth = 1f)
        assertThat(g.bars).hasSize(1)
        assertThat(g.bars[0].rect.height).isWithin(0.01f).of(10f * signalBarFraction(-60))
        assertThat(g.bars[0].network).isEqualTo(ChartNetworkType.ThreeG)
    }

    @Test
    fun minutesWithoutReadingMergeIntoOneHatchedRun() {
        val data = SignalBarsData(listOf(sample(-90), sample(null), sample(null), sample(-90), sample(null)))
        val g = signalBarsGeometry(data, width = 50f, height = 10f, gap = 0f, minBarWidth = 1f)
        assertThat(g.bars).hasSize(2)
        assertThat(g.unknownRuns).hasSize(2)
        assertThat(g.unknownRuns[0].left).isWithin(0.01f).of(10f)
        assertThat(g.unknownRuns[0].right).isWithin(0.01f).of(30f)
        assertThat(g.unknownRuns[1].right).isWithin(0.01f).of(50f)
    }

    @Test
    fun changeTicksSitOnTheirBarAndIgnoreBadIndexes() {
        val data = SignalBarsData(List(10) { sample(-90) }, changeIndexes = listOf(5, 5, -1, 40))
        val g = signalBarsGeometry(data, width = 100f, height = 10f, gap = 0f, minBarWidth = 1f)
        assertThat(g.changeXs).hasSize(1)
        assertThat(g.changeXs[0]).isWithin(0.01f).of(55f)
    }

    @Test
    fun emptyOrZeroSizeGivesNothing() {
        assertThat(signalBarsGeometry(SignalBarsData(emptyList()), 100f, 10f, 2f, 1f).bars).isEmpty()
        assertThat(signalBarsGeometry(SignalBarsData(listOf(sample(-90))), 0f, 10f, 2f, 1f).bars).isEmpty()
    }

    @Test
    fun aMetricScaleSetsTheBarHeight() {
        // RSRQ on -20..-3 dB: -11.5 dB is half height; SINR on -10..30 dB: 30 dB is full height.
        assertThat(signalBarFraction(-12, SignalMetric.Rsrq.scaleMin, SignalMetric.Rsrq.scaleMax)).isWithin(0.03f).of(0.47f)
        assertThat(signalBarFraction(30, SignalMetric.Sinr.scaleMin, SignalMetric.Sinr.scaleMax)).isEqualTo(1f)
        assertThat(signalBarFraction(-30, SignalMetric.Sinr.scaleMin, SignalMetric.Sinr.scaleMax)).isEqualTo(SIGNAL_BAR_MIN_FRACTION)
        val g = signalBarsGeometry(
            SignalBarsData(listOf(sample(-3), sample(-20))), width = 10f, height = 10f, gap = 0f, minBarWidth = 1f,
            scaleMin = -20, scaleMax = -3,
        )
        assertThat(g.bars[0].rect.top).isEqualTo(0f)
        assertThat(g.bars[1].rect.top).isWithin(1e-4f).of(10f - SIGNAL_BAR_MIN_FRACTION * 10f)
    }

    @Test
    fun signalHistoryNeedsOneReadingPerMinuteInEveryMetric() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SignalHistoryData(
                series = listOf(SignalMetricSeries(SignalMetric.Rsrp, listOf(-90, -91))),
                networks = listOf(ChartNetworkType.FourG),
                startMillis = 0L,
                endMillis = 60_000L,
                zone = java.time.ZoneOffset.UTC,
            )
        }
    }

    @Test
    fun signalHistoryBarsCarryTheNetworkOfEachMinuteAndTheCellChanges() {
        val data = SignalHistoryData(
            series = listOf(SignalMetricSeries(SignalMetric.Sinr, listOf(10, null, 20))),
            networks = listOf(ChartNetworkType.FourG, null, ChartNetworkType.FiveG),
            cellChangeIndexes = listOf(2),
            startMillis = 0L,
            endMillis = 180_000L,
            zone = java.time.ZoneOffset.UTC,
        )
        val bars = data.barsOf(data.series.single())
        assertThat(bars.samples.map { it.network }).containsExactly(ChartNetworkType.FourG, null, ChartNetworkType.FiveG).inOrder()
        assertThat(bars.samples[1].dbm).isNull()
        assertThat(bars.changeIndexes).containsExactly(2)
    }
}
