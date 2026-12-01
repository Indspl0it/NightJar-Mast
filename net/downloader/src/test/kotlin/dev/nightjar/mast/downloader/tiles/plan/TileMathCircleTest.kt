package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TileMathCircleTest {

    private val circle = CircleArea.boundsAround(lat = 12.9, lon = 40.5)

    @Test
    fun theCircleHoldsFewerTilesThanItsBoundingBoxAndAboutItsShare() {
        for (z in listOf(12, 13, 14)) {
            val inCircle = TileMath.countCircle(circle, z..z)
            val inBox = TileMath.countFor(circle, z..z)
            assertTrue(inCircle < inBox, "z$z: $inCircle in the circle, $inBox in the box")
            // pi / 4 of the box is 78.5 percent. Tiles on the edge add a little.
            assertTrue(inCircle * 100 > inBox * 70, "z$z: $inCircle of $inBox")
        }
    }

    @Test
    fun theCountIsTheNumberOfEnumeratedTiles() {
        val tiles = TileMath.enumerateCircle(circle, 0..14)

        assertEquals(TileMath.countCircle(circle, 0..14), tiles.size.toLong())
        assertEquals(tiles.size, tiles.toSet().size, "no tile twice")
        assertEquals((0..14).toSet(), tiles.map { it.z }.toSet())
    }

    @Test
    fun everyTileLiesInTheBoundingBoxAndTheCentreTileIsIn() {
        val tiles = TileMath.enumerateCircle(circle, 6..13)
        val centre = tiles.filter { it.z == 13 }.first { tile ->
            val bounds = TileMath.boundsOf(TileRange(13, tile.x, tile.x, tile.y, tile.y))
            bounds.contains(CircleArea.centreLat(circle), CircleArea.centreLon(circle))
        }

        assertTrue(centre.z == 13)
        for (z in 6..13) {
            val range = TileMath.rangeFor(circle, z)
            tiles.filter { it.z == z }.forEach { tile ->
                assertTrue(tile.x in range.xMin..range.xMax && tile.y in range.yMin..range.yMax)
            }
        }
    }

    @Test
    fun theCornersOfTheBoundingBoxAreLeftOut() {
        val z = 12
        val range = TileMath.rangeFor(circle, z)
        val tiles = TileMath.enumerateCircle(circle, z..z).toSet()

        assertTrue(TileCoord(z, range.xMin, range.yMin) !in tiles)
        assertTrue(TileCoord(z, range.xMax, range.yMax) !in tiles)
        assertTrue(TileCoord(z, range.xMin, range.yMax) !in tiles)
        assertTrue(TileCoord(z, range.xMax, range.yMin) !in tiles)
    }

    @Test
    fun zoomZeroIsOneTile() {
        assertEquals(listOf(TileCoord(0, 0, 0)), TileMath.enumerateCircle(circle, 0..0))
    }

    @Test
    fun aTooLargePlanIsRefused() {
        assertFailsWith<IllegalArgumentException> { TileMath.enumerateCircle(circle, 0..22) }
    }

    @Test
    fun theBoundsOfABlockAreTheOuterEdgesOfItsTiles() {
        val bounds = TileMath.boundsOf(TileRange(z = 2, xMin = 1, xMax = 2, yMin = 1, yMax = 1))

        assertEquals(-90.0, bounds.west, 1e-9)
        assertEquals(90.0, bounds.east, 1e-9)
        assertEquals(0.0, bounds.south, 1e-9)
        assertEquals(66.5132604, bounds.north, 1e-6)
    }

    @Test
    fun theBoundsOfABlockGiveTheSameBlockBack() {
        for ((z, x, y) in listOf(Triple(0, 0, 0), Triple(5, 12, 20), Triple(10, 508, 511), Triple(14, 8123, 5230))) {
            val range = TileRange(z, x, x + minOf(3, (1 shl z) - 1 - x), y, y + minOf(3, (1 shl z) - 1 - y))
            assertEquals(range, TileMath.rangeFor(TileMath.boundsOf(range), z), "z$z $x $y")
        }
    }
}
