package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CircleAreaTest {

    @Test
    fun theCentreSnapsToTheGridSoARequestRevealsTheGridPointOnly() {
        val box = CircleArea.boundsAround(lat = 12.9, lon = 40.51)

        assertEquals(12.875, CircleArea.centreLat(box), 1e-9)
        assertEquals(40.5, CircleArea.centreLon(box), 1e-9)
        assertTrue(CircleArea.isCircleBox(box))
        // Two positions in the same grid cell give the same box.
        assertEquals(box, CircleArea.boundsAround(lat = 12.88, lon = 40.49))
    }

    @Test
    fun thePositionIsAlwaysAtLeastFiftyKilometresFromTheEdgeOfTheCircle() {
        val slack = CircleArea.PLAN_RADIUS_KM - CircleArea.RADIUS_KM
        for (lat in listOf(-60.0, -33.9, 0.0, 12.9, 45.03, 60.0, 70.0)) {
            for (lon in listOf(-170.0, -77.04, 0.0, 8.05, 63.41, 150.3)) {
                val box = CircleArea.boundsAround(lat, lon)
                val away = CircleArea.distanceKm(lat, lon, CircleArea.centreLat(box), CircleArea.centreLon(box))
                assertTrue(away < slack, "$lat,$lon is $away km from its grid point, the slack is $slack km")
                assertTrue(CircleArea.contains(box, lat, lon))
            }
        }
    }

    @Test
    fun theCircleBoxIsFoundFromItsEdgesAndNoOtherBoxIsOne() {
        assertFalse(CircleArea.isCircleBox(GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)))
        val circle = CircleArea.boundsAround(10.0, 20.0)
        assertFalse(CircleArea.isCircleBox(circle.copy(east = circle.east + 0.01)))
        assertFalse(CircleArea.isCircleBox(circle.copy(north = circle.north - 0.01)))
        // A circle cut at the pole is a plain rectangle.
        assertFalse(CircleArea.isCircleBox(CircleArea.boundsAround(89.99, 10.0)))
    }

    @Test
    fun aCircleBoxHoldsItsCircleAndNotTheCornersOfItsBox() {
        val box = CircleArea.boundsAround(12.875, 40.5)
        val lat = CircleArea.centreLat(box)
        val lon = CircleArea.centreLon(box)
        val halfHeight = (box.north - box.south) / 2
        val halfWidth = (box.east - box.west) / 2

        assertTrue(CircleArea.contains(box, lat, lon))
        assertTrue(CircleArea.contains(box, lat + halfHeight * 0.95, lon))
        assertTrue(CircleArea.contains(box, lat, lon - halfWidth * 0.95))
        // The corner is inside the box, 70 km from the centre.
        assertTrue(box.contains(lat + halfHeight * 0.9, lon + halfWidth * 0.9))
        assertFalse(CircleArea.contains(box, lat + halfHeight * 0.9, lon + halfWidth * 0.9))
        assertFalse(CircleArea.contains(box, lat + halfHeight * 1.2, lon))
    }

    @Test
    fun aPlainBoxHoldsItsWholeRectangle() {
        val box = GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)

        assertTrue(CircleArea.contains(box, 11.99, 21.99))
        assertFalse(CircleArea.contains(box, 12.01, 21.0))
    }

    @Test
    fun theDistanceIsTheGreatCircleDistance() {
        assertEquals(0.0, CircleArea.distanceKm(10.0, 20.0, 10.0, 20.0), 1e-9)
        // One degree of latitude is about 111 km.
        assertTrue(abs(CircleArea.distanceKm(10.0, 20.0, 11.0, 20.0) - 111.2) < 0.5)
        // One degree of longitude at 60 degrees is about half of that.
        assertTrue(abs(CircleArea.distanceKm(60.0, 20.0, 60.0, 21.0) - 55.8) < 0.5)
    }

    @Test
    fun theZoomRangeIsTheWholeRangeOfTheTileSource() {
        assertEquals(0..14, CircleArea.ZOOMS)
        assertEquals(14, CircleArea.SOURCE_MAX_ZOOM)
    }
}
