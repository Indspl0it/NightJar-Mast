package dev.nightjar.mast.policy.triggers.place

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceOutlineTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val target = PlaceTarget.ToLevel(Level.GUARD)

    /** An L-shaped outline about 4 km wide, made up. The point (10.01, 20.03) is outside the L. */
    private val ell = listOf(
        GeoPoint(10.00, 20.00),
        GeoPoint(10.00, 20.04),
        GeoPoint(10.02, 20.04),
        GeoPoint(10.02, 20.02),
        GeoPoint(10.04, 20.02),
        GeoPoint(10.04, 20.00),
    )

    @Test
    fun `a place with an outline checks the exact shape`() {
        val place = Place.withOutline("city", ell, target)!!
        assertThat(place.contains(10.01, 20.01)).isTrue()
        assertThat(place.contains(10.03, 20.01)).isTrue()
        // In the notch of the L: inside the circle, outside the outline.
        assertThat(place.contains(10.03, 20.03)).isFalse()
        assertThat(place.contains(10.10, 20.10)).isFalse()
        assertThat(place.contains(-10.0, 20.0)).isFalse()
    }

    @Test
    fun `a circle place still checks the radius`() {
        val circle = place()
        assertThat(circle.contains(CENTER_LAT + 200 / M_PER_DEG, CENTER_LON)).isTrue()
        assertThat(circle.contains(CENTER_LAT + 300 / M_PER_DEG, CENTER_LON)).isFalse()
    }

    @Test
    fun `the centre and the radius come from the outline`() {
        val place = Place.withOutline("city", ell, target)!!
        assertThat(place.lat).isWithin(0.002).of(10.0167)
        assertThat(place.lon).isWithin(0.002).of(20.0167)
        // The area is 0.0008 + 0.0004 square degrees, about 1.5 x 10^7 square metres: a radius near 2.2 km.
        assertThat(place.radiusM).isWithin(150.0).of(2_160.0)
    }

    @Test
    fun `a closing corner is dropped and a long ring is thinned`() {
        val closed = Place.withOutline("a", ell + ell.first(), target)!!
        assertThat(closed.outline).hasSize(ell.size)
        val many = (0 until 1000).map {
            val angle = Math.toRadians(it * 0.36)
            GeoPoint(10.0 + 0.05 * Math.sin(angle), 20.0 + 0.05 * Math.cos(angle))
        }
        val thinned = Place.withOutline("b", many, target)!!
        assertThat(thinned.outline!!.size).isAtMost(Place.MAX_OUTLINE_POINTS)
        assertThat(thinned.contains(10.0, 20.0)).isTrue()
    }

    @Test
    fun `a ring with no area or too few corners is not a place`() {
        assertThat(Place.withOutline("x", listOf(GeoPoint(1.0, 1.0), GeoPoint(2.0, 2.0)), target)).isNull()
        assertThat(Place.withOutline("x", listOf(GeoPoint(1.0, 1.0), GeoPoint(2.0, 2.0), GeoPoint(3.0, 3.0)), target)).isNull()
        assertFailsWith<IllegalArgumentException> {
            Place("x", 10.0, 20.0, 500.0, target, outline = listOf(GeoPoint(1.0, 1.0), GeoPoint(2.0, 2.0)))
        }
    }

    @Test
    fun `an outline wider than the span limit is not valid`() {
        val wide = listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 30.0), GeoPoint(1.0, 15.0))
        assertThat(Place.withOutline("x", wide, target)).isNull()
    }

    @Test
    fun `an outline survives a restart and a bad stored outline leaves a circle`() = runTest {
        val file = File(folder.root, "policy/places.json")
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(file, io)
        val city = Place.withOutline("city", ell, target, name = "Test city")!!
        assertThat(store.put(city)).isTrue()
        assertThat(FilePlaceStore(file, io).places.first()).containsExactly(city)

        val broken = folder.newFile("broken.json")
        broken.writeText("""[{"id": "park", "lat": 10.0, "lon": 20.0, "level": "lockdown", "outline": [1.0, 2.0, 3.0]}]""")
        val read = FilePlaceStore(broken, io).places.first()
        assertThat(read).hasSize(1)
        assertThat(read.single().outline).isNull()
    }
}
