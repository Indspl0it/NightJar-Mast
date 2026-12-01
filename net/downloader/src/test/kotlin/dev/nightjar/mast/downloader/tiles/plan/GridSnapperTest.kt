package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GridSnapperTest {

    @Test
    fun wideBoxSnapsOutwardToTheOneDegreeGrid() {
        val snapped = GridSnapper.snapWide(GeoBox(south = 10.2, west = 20.6, north = 12.8, east = 23.1))
        assertEquals(GeoBox(south = 10.0, west = 20.0, north = 13.0, east = 24.0), snapped)
    }

    @Test
    fun smallWideBoxGrowsToAtLeastTwoByTwoCells() {
        val snapped = GridSnapper.snapWide(GeoBox(south = 10.2, west = 20.6, north = 10.4, east = 20.7))
        assertEquals(GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0), snapped)
    }

    @Test
    fun wideBoxOnExactGridLinesKeepsItsSizeWhenAlreadyLargeEnough() {
        val box = GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 23.0)
        assertEquals(box, GridSnapper.snapWide(box))
    }

    @Test
    fun widePointBoxBecomesTwoByTwoCells() {
        val snapped = GridSnapper.snapWide(GeoBox(south = 5.0, west = 5.0, north = 5.0, east = 5.0))
        assertEquals(GeoBox(south = 5.0, west = 5.0, north = 7.0, east = 7.0), snapped)
    }

    @Test
    fun wideBoxAtThePoleGrowsTowardTheEquator() {
        val snapped = GridSnapper.snapWide(GeoBox(south = 89.9, west = 10.0, north = 90.0, east = 10.5))
        assertEquals(GeoBox(south = 88.0, west = 10.0, north = 90.0, east = 12.0), snapped)
    }

    @Test
    fun wideBoxAtTheAntimeridianGrowsWestward() {
        val snapped = GridSnapper.snapWide(GeoBox(south = 0.2, west = 179.5, north = 0.4, east = 180.0))
        assertEquals(GeoBox(south = 0.0, west = 178.0, north = 2.0, east = 180.0), snapped)
    }

    @Test
    fun halfDegreeBoxSnapsOutwardToTheHalfDegreeGrid() {
        val snapped = GridSnapper.snapOutward(GeoBox(south = 10.2, west = 20.6, north = 10.4, east = 20.7), 0.5, 1)
        assertEquals(GeoBox(south = 10.0, west = 20.5, north = 10.5, east = 21.0), snapped)
    }

    @Test
    fun halfDegreeBoxContainsTheRequestedBox() {
        val requested = GeoBox(south = -3.7, west = 101.2, north = -3.1, east = 102.9)
        val snapped = GridSnapper.snapOutward(requested, 0.5, 1)
        assertTrue(snapped.south <= requested.south && snapped.north >= requested.north)
        assertTrue(snapped.west <= requested.west && snapped.east >= requested.east)
        assertEquals(0.0, abs(snapped.south % 0.5))
        assertEquals(0.0, abs(snapped.west % 0.5))
        assertEquals(0.0, abs(snapped.north % 0.5))
        assertEquals(0.0, abs(snapped.east % 0.5))
    }

    @Test
    fun halfDegreePointBoxOnAGridCornerGrowsByOneCell() {
        val snapped = GridSnapper.snapOutward(GeoBox(south = 10.0, west = 20.5, north = 10.0, east = 20.5), 0.5, 1)
        assertEquals(GeoBox(south = 10.0, west = 20.5, north = 10.5, east = 21.0), snapped)
    }

    @Test
    fun snappingIsIdempotent() {
        val once = GridSnapper.snapWide(GeoBox(south = 10.2, west = 20.6, north = 11.4, east = 21.1))
        assertEquals(once, GridSnapper.snapWide(once))
        val half = GridSnapper.snapOutward(GeoBox(south = 10.2, west = 20.6, north = 11.4, east = 21.1), 0.5, 1)
        assertEquals(half, GridSnapper.snapOutward(half, 0.5, 1))
    }

    @Test
    fun coarsePositionProposesATwoByTwoWideBoxThatContainsIt() {
        val box = GridSnapper.proposeAround(lat = 10.3, lon = 20.6, random = Random(1))
        assertEquals(2.0, box.north - box.south)
        assertEquals(2.0, box.east - box.west)
        assertEquals(0.0, abs(box.south % 1.0))
        assertEquals(0.0, abs(box.west % 1.0))
        assertTrue(box.contains(10.3, 20.6))
    }

    @Test
    fun coarsePositionOnAGridLineStillFallsInsideTheProposal() {
        repeat(20) { seed ->
            val box = GridSnapper.proposeAround(lat = 10.5, lon = -20.5, random = Random(seed))
            assertTrue(box.contains(10.5, -20.5))
            assertEquals(2.0, box.north - box.south)
            assertEquals(2.0, box.east - box.west)
        }
    }

    @Test
    fun coarsePositionNearTheCornerOfTheWorldStaysInsideTheWorld() {
        repeat(20) { seed ->
            val box = GridSnapper.proposeAround(lat = 90.0, lon = 180.0, random = Random(seed))
            assertEquals(GeoBox(south = 88.0, west = 178.0, north = 90.0, east = 180.0), box)
            assertTrue(box.contains(90.0, 180.0))
        }
    }

    @Test
    fun proposalWithQuarterDegreeCellsFormsTwoByTwoBlock() {
        val box = GridSnapper.proposeAround(lat = 10.26, lon = 20.01, stepDegrees = 0.25, cells = 2, random = Random(1))
        assertEquals(0.5, box.north - box.south)
        assertEquals(0.5, box.east - box.west)
        assertTrue(box.contains(10.26, 20.01))
    }

    @Test
    fun proposalPicksOneOfFourPlacementsSoTheBoxDoesNotRevealThePointSide() {
        val boxes = (0 until 200).map { GridSnapper.proposeAround(lat = 10.3, lon = 20.6, random = Random(it)) }.toSet()
        val expected = setOf(
            GeoBox(9.0, 19.0, 11.0, 21.0),
            GeoBox(9.0, 20.0, 11.0, 22.0),
            GeoBox(10.0, 19.0, 12.0, 21.0),
            GeoBox(10.0, 20.0, 12.0, 22.0),
        )
        assertEquals(expected, boxes)
    }

    @Test
    fun proposalIsRepeatableForTheSameSeed() {
        val a = GridSnapper.proposeAround(lat = 10.3, lon = 20.6, random = Random(5))
        val b = GridSnapper.proposeAround(lat = 10.3, lon = 20.6, random = Random(5))
        assertEquals(a, b)
    }

    @Test
    fun badInputIsRefused() {
        assertFailsWith<IllegalArgumentException> { GridSnapper.snapOutward(GeoBox(0.0, 0.0, 1.0, 1.0), 0.3, 1) }
        assertFailsWith<IllegalArgumentException> { GridSnapper.snapOutward(GeoBox(0.0, 0.0, 1.0, 1.0), 2.0, 1) }
        assertFailsWith<IllegalArgumentException> { GridSnapper.snapOutward(GeoBox(0.0, 0.0, 1.0, 1.0), 1.0, 0) }
        assertFailsWith<IllegalArgumentException> { GridSnapper.proposeAround(Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { GridSnapper.proposeAround(91.0, 0.0) }
        assertFailsWith<IllegalArgumentException> { GridSnapper.proposeAround(0.0, 0.0, cells = 3) }
        assertFailsWith<IllegalArgumentException> { GeoBox(south = 2.0, west = 0.0, north = 1.0, east = 1.0) }
        assertFailsWith<IllegalArgumentException> {
            GeoBox(south = 0.0, west = 0.0, north = Double.POSITIVE_INFINITY, east = 1.0)
        }
    }
}
