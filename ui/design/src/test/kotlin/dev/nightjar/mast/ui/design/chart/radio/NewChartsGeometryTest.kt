package dev.nightjar.mast.ui.design.chart.radio

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import org.junit.Assert.assertThrows
import org.junit.Test

class NewChartsGeometryTest {
    private val carriers = listOf(
        Carrier("n78", 100, true, ChartNetworkType.FiveG),
        Carrier("n41", 20, false, ChartNetworkType.FiveG),
    )

    @Test
    fun carrierSegmentsFollowBandwidthAndFillTheWidth() {
        val s = carrierSegments(carriers, 328f, 3f, 8f)
        assertThat(s[0].x1).isEqualTo(0f)
        assertThat(s[1].x2).isEqualTo(328f)
        assertThat(s[1].x1 - s[0].x2).isWithin(0.01f).of(3f)
        assertThat((s[0].x2 - s[0].x1) / (s[1].x2 - s[1].x1)).isWithin(0.05f).of(5f)
    }

    @Test
    fun aTinyCarrierKeepsTheMinimumWidth() {
        val s = carrierSegments(listOf(carriers[0], Carrier("n1", 1, false, null)), 328f, 3f, 8f)
        assertThat(s[1].x2 - s[1].x1).isAtLeast(7.99f)
        assertThat(s[1].x2).isEqualTo(328f)
    }

    @Test
    fun noCarriersGiveNoSegmentsAndABadBandwidthIsRefused() {
        assertThat(carrierSegments(emptyList(), 100f, 3f, 8f)).isEmpty()
        assertThrows(IllegalArgumentException::class.java) { Carrier("n1", 0, false, null) }
    }

    @Test
    fun neighbourBarsUseTheFixedScale() {
        assertThat(neighbourFraction(-140)).isEqualTo(0f)
        assertThat(neighbourFraction(-44)).isEqualTo(1f)
        assertThat(neighbourFraction(-92)).isWithin(0.001f).of(0.5f)
        assertThat(neighbourFraction(-200)).isEqualTo(0f)
    }

    @Test
    fun anUnknownLevelHasNoFillAndAWeakOneKeepsAMinimum() {
        val unknown = neighbourBarGeometry(NeighbourRow("a", null, null), 328f, 74f, 50f, 8f, 8f, false)
        assertThat(unknown.fillWidth).isNull()
        val weak = neighbourBarGeometry(NeighbourRow("a", -140, null), 328f, 74f, 50f, 8f, 8f, false)
        assertThat(weak.fillWidth).isEqualTo(8f)
        assertThat(weak.trackLeft).isEqualTo(82f)
    }
}
