package dev.nightjar.mast.ui.design.chart.tower

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class MiniMapGeometryTest {
    @Test
    fun scaleBarUsesTheLongestStepThatFits() {
        // 2000 m across, 28 % is 560 m, so the bar is 500 m.
        val (metres, px) = miniMapScaleBar(2_000.0, 400f)
        assertThat(metres).isEqualTo(500)
        assertThat(px).isWithin(0.01f).of(100f)
    }

    @Test
    fun scaleBarHasAFloorForVeryCloseViews() {
        assertThat(miniMapScaleBar(5.0, 300f).first).isEqualTo(10)
    }

    @Test
    fun scaleBarGrowsToKilometres() {
        assertThat(miniMapScaleBar(40_000.0, 300f).first).isEqualTo(10_000)
    }

    @Test
    fun radiusScalesWithTheView() {
        assertThat(miniMapRadiusPx(400.0, 2_000.0, 400f)).isWithin(0.01f).of(80f)
    }

    @Test
    fun aPlaceNeedsAPositiveRadiusAndAFiniteOffset() {
        assertThrows(IllegalArgumentException::class.java) { MiniMapPlace(0.0, 0.0, 0.0, "Home") }
        assertThrows(IllegalArgumentException::class.java) { MiniMapPlace(Double.NaN, 0.0, 100.0, "Home") }
        assertThat(MiniMapPlace(300.0, -200.0, 500.0, "Home").label).isEqualTo("Home")
    }

    @Test
    fun badDataIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { MiniMapData(0.0, null, MiniMapCentre.Known) }
        assertThrows(IllegalArgumentException::class.java) { MiniMapData(100.0, -1.0, MiniMapCentre.Known) }
        assertThrows(IllegalArgumentException::class.java) { MiniMapData(Double.NaN, null, MiniMapCentre.Known) }
    }
}
