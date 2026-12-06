package dev.nightjar.mast.ui.map.cell

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.AreaKey
import org.junit.Test

class AreaLabelTest {
    @Test
    fun aGpsAreaShowsTheCentreOfItsGeohashCell() {
        val label = AreaKey.parse("gps:ezs42")?.label()

        assertThat(label).isInstanceOf(AreaLabel.Gps::class.java)
        val gps = label as AreaLabel.Gps
        // The cell ezs42 holds 42.605, -5.603 and is about 0.044 degrees wide.
        assertThat(gps.latitude).isWithin(0.03).of(42.605)
        assertThat(gps.longitude).isWithin(0.03).of(-5.603)
    }

    @Test
    fun theLabelOfAPositionAreaIsNearThePosition() {
        val label = AreaKey.gps(52.3702, 4.8952)?.label() as AreaLabel.Gps

        assertThat(label.latitude).isWithin(0.03).of(52.3702)
        assertThat(label.longitude).isWithin(0.03).of(4.8952)
    }

    @Test
    fun aTowerAreaShowsTheNetworkAndTheTrackingArea() {
        val label = AreaKey.tower("001-01", 4660L)?.label()

        assertThat(label).isEqualTo(AreaLabel.Tower("001-01", 4660L))
    }

    @Test
    fun aGeohashThatIsNotValidGivesNoLabel() {
        assertThat(geohashCentre("")).isNull()
        assertThat(geohashCentre("ezs4a")).isNull()
        assertThat(geohashCentre("EZS42")).isNull()
    }
}
