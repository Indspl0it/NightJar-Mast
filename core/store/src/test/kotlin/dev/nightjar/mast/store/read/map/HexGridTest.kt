package dev.nightjar.mast.store.read.map

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HexGridTest {

    @Test
    fun theSamePointAlwaysGivesTheSameCell() {
        val a = HexGrid.cellOf(52, 52.5200, 13.4050)
        val b = HexGrid.cellOf(52, 52.5200, 13.4050)
        assertEquals(a, b)
    }

    @Test
    fun theCentreOfACellIsInsideTheSameCell() {
        val points = listOf(
            Triple(52, 52.52, 13.405),
            Triple(-34, -33.87, 151.21),
            Triple(0, 0.0, 0.0),
            Triple(37, 37.77, -122.42),
            Triple(85, 89.0, 170.0),
        )
        for ((ref, lat, lon) in points) {
            val cell = HexGrid.cellOf(ref, lat, lon)
            val centre = HexGrid.centerOf(cell)
            assertEquals(cell, HexGrid.cellOf(ref, centre.lat, centre.lon), "centre of $lat,$lon")
        }
    }

    @Test
    fun theCentreIsCloseToThePointAndWithinOneEdgeOfIt() {
        val cell = HexGrid.cellOf(52, 52.5200, 13.4050)
        val centre = HexGrid.centerOf(cell)
        val metres = distanceM(52.5200, 13.4050, centre.lat, centre.lon)
        assertTrue(metres <= HexGrid.CELL_EDGE_M * 1.05, "distance $metres")
    }

    @Test
    fun theReferenceLatitudeIsInTheIndex() {
        val cell = HexGrid.cellOf(52, 52.5, 13.4)
        assertEquals(52, HexGrid.refLatOfCell(cell))
        assertEquals(-34, HexGrid.refLatOfCell(HexGrid.cellOf(-34, -33.9, 151.2)))
        assertNotEquals(HexGrid.cellOf(52, 52.5, 13.4), HexGrid.cellOf(51, 52.5, 13.4))
    }

    @Test
    fun anIndexIsPositive() {
        assertTrue(HexGrid.cellOf(85, 89.9, 179.9) > 0)
        assertTrue(HexGrid.cellOf(-85, -89.9, -179.9) > 0)
    }

    @Test
    fun pointsInsideOneCellShareItAndFarPointsDoNot() {
        val a = HexGrid.cellOf(52, 52.5200, 13.4050)
        val centre = HexGrid.centerOf(a)
        // 100 m from the centre is inside the cell (the inner radius is about 520 m).
        assertEquals(a, HexGrid.cellOf(52, centre.lat + 100 / 111_000.0, centre.lon))
        assertEquals(a, HexGrid.cellOf(52, centre.lat, centre.lon + 100 / (111_000.0 * kotlin.math.cos(Math.toRadians(52.0)))))
        // 5 km east.
        assertNotEquals(a, HexGrid.cellOf(52, centre.lat, centre.lon + 5_000 / (111_000.0 * kotlin.math.cos(Math.toRadians(52.0)))))
    }

    @Test
    fun theSixCornersAreOneEdgeFromTheCentre() {
        val cell = HexGrid.cellOf(52, 52.5200, 13.4050)
        val centre = HexGrid.centerOf(cell)
        val corners = HexGrid.cornersOf(cell)
        assertEquals(6, corners.size)
        for (corner in corners) {
            val metres = distanceM(centre.lat, centre.lon, corner.lat, corner.lon)
            assertTrue(abs(metres - HexGrid.CELL_EDGE_M) < 15.0, "corner distance $metres")
        }
    }

    @Test
    fun theReferenceLatitudeIsAWholeDegreeInsideTheUsableRange() {
        assertEquals(53, HexGrid.refLatOf(52.6))
        assertEquals(85, HexGrid.refLatOf(89.0))
        assertEquals(-85, HexGrid.refLatOf(-90.0))
    }

    @Test
    fun aPointNotOnTheEarthIsRefused() {
        assertFailsWith<IllegalArgumentException> { HexGrid.cellOf(52, Double.NaN, 13.0) }
        assertFailsWith<IllegalArgumentException> { HexGrid.cellOf(52, 91.0, 13.0) }
        assertFailsWith<IllegalArgumentException> { HexGrid.cellOf(52, 52.0, 181.0) }
        assertFailsWith<IllegalArgumentException> { HexGrid.cellOf(86, 52.0, 13.0) }
        assertFailsWith<IllegalArgumentException> { HexGrid.refLatOf(Double.POSITIVE_INFINITY) }
    }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6_371_008.8
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2)
        return 2 * r * Math.asin(Math.sqrt(h))
    }
}
