package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TowerPositionUncertaintyTest {

    @Test
    fun `the range is rounded up to whole metres`() {
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, 120.2)).isEqualTo(121)
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, 120.0)).isEqualTo(120)
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, 0.0)).isEqualTo(0)
    }

    @Test
    fun `a tower with no position has no uncertainty`() {
        assertThat(TowerPositionUncertainty.metres(null, 13.4, 120.0)).isNull()
        assertThat(TowerPositionUncertainty.metres(52.5, null, 120.0)).isNull()
        assertThat(TowerPositionUncertainty.metres(Double.NaN, 13.4, 120.0)).isNull()
    }

    @Test
    fun `a range that is not known or not valid gives null`() {
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, null)).isNull()
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, -1.0)).isNull()
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, Double.NaN)).isNull()
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, Double.POSITIVE_INFINITY)).isNull()
    }

    @Test
    fun `a very large range is capped`() {
        assertThat(TowerPositionUncertainty.metres(52.5, 13.4, 9.0e9)).isEqualTo(TowerPositionUncertainty.MAX_UNCERTAINTY_M)
    }
}
