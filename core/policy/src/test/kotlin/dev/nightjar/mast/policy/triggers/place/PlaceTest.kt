package dev.nightjar.mast.policy.triggers.place

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PlaceTest {
    @Test
    fun `the distance to a point north of the centre is right`() {
        assertThat(place().distanceM(CENTER_LAT + 300 / M_PER_DEG, CENTER_LON)).isWithin(0.5).of(300.0)
    }

    @Test
    fun `two places are the same circle when the centre and the radius match`() {
        assertThat(place().sameCircleAs(place(radiusM = Place.DEFAULT_RADIUS_M))).isTrue()
        assertThat(place().sameCircleAs(place(radiusM = 500.0))).isFalse()
        assertThat(place().sameCircleAs(place().copy(lat = CENTER_LAT + 0.001))).isFalse()
    }
}
