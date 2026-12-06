package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TileMathTest {

    private val world = GeoBox(south = -85.0, west = -180.0, north = 85.0, east = 180.0)

    @Test
    fun worldBoxHasTheFullGridAtEachZoom() {
        assertEquals(1L, TileMath.rangeFor(world, 0).count)
        assertEquals(4L, TileMath.rangeFor(world, 1).count)
        assertEquals(16L, TileMath.rangeFor(world, 2).count)
        assertEquals(21L, TileMath.countFor(world, 0..2))
    }

    @Test
    fun boxThatOnlyTouchesATileBorderDoesNotAddTheNeighbour() {
        // East of the prime meridian, north of the equator: one tile at zoom 1.
        val range = TileMath.rangeFor(GeoBox(south = 0.0, west = 0.0, north = 60.0, east = 180.0), 1)
        assertEquals(TileRange(z = 1, xMin = 1, xMax = 1, yMin = 0, yMax = 0), range)
    }

    @Test
    fun tinyBoxStillHasOneTile() {
        val range = TileMath.rangeFor(GeoBox(10.1, 20.1, 10.1, 20.1), 5)
        assertEquals(1L, range.count)
    }

    @Test
    fun northIsTheTopRow() {
        val north = TileMath.rangeFor(GeoBox(60.0, 0.0, 61.0, 1.0), 6)
        val south = TileMath.rangeFor(GeoBox(-61.0, 0.0, -60.0, 1.0), 6)
        assertTrue(north.yMax < south.yMin)
    }

    @Test
    fun polarBoxIsClampedToTheMercatorLimit() {
        val range = TileMath.rangeFor(GeoBox(88.0, 10.0, 90.0, 12.0), 4)
        assertEquals(0, range.yMin)
    }

    @Test
    fun enumerationMatchesTheCountAndHasNoDuplicates() {
        val box = GeoBox(10.0, 20.0, 12.0, 22.0)
        val tiles = TileMath.enumerate(box, 0..8)
        assertEquals(TileMath.countFor(box, 0..8), tiles.size.toLong())
        assertEquals(tiles.size, tiles.toSet().size)
        for (t in tiles) {
            val r = TileMath.rangeFor(box, t.z)
            assertTrue(t.x in r.xMin..r.xMax && t.y in r.yMin..r.yMax)
        }
    }

    @Test
    fun enumerationRefusesAHugePlan() {
        assertFailsWith<IllegalArgumentException> { TileMath.enumerate(world, 0..16) }
        assertFailsWith<IllegalArgumentException> { TileMath.enumerate(GeoBox(10.0, 20.0, 20.0, 30.0), 0..15) }
    }

    @Test
    fun aroundMePackOfTheLargestSizeFitsTheCap() {
        val pack = GeoBox(south = 10.0, west = 20.0, north = 10.5, east = 20.5)
        assertTrue(TileMath.countFor(pack, 0..16) <= TileMath.MAX_PLAN_TILES)
        val block = GeoBox(south = 10.0, west = 20.0, north = 11.0, east = 21.0)
        assertTrue(TileMath.countFor(block, 0..16) <= TileMath.MAX_PLAN_TILES)
    }

    @Test
    fun invalidTilesAndZoomsAreRefused() {
        assertFailsWith<IllegalArgumentException> { TileCoord(z = 1, x = 2, y = 0) }
        assertFailsWith<IllegalArgumentException> { TileCoord(z = -1, x = 0, y = 0) }
        assertFailsWith<IllegalArgumentException> { TileMath.rangeFor(world, 23) }
    }
}
