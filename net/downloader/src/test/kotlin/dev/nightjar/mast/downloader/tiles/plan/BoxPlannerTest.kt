package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BoxPlannerTest {

    // Synthetic viewport. It is not a real place.
    private val viewport = GeoBox(south = 10.2, west = 20.6, north = 10.4, east = 20.7)

    @Test
    fun wideBoxIsPlannedAsWholeSnappedBoxNotAsTheViewport() {
        val plan = BoxPlanner.planWide(viewport, Random(1))
        assertEquals(GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0), plan.box)
        assertEquals(BoxKind.TilesBox, plan.kind)
        assertEquals("tiles_box", plan.kind.dbValue)
        assertTrue(plan.box.north - plan.box.south >= 2.0 && plan.box.east - plan.box.west >= 2.0)
    }

    @Test
    fun wideBoxCoversZoomZeroToTwelve() {
        val plan = BoxPlanner.planWide(viewport, Random(1))
        assertEquals(0..12, plan.zooms)
        assertEquals((0..12).toSet(), plan.tiles.map { it.z }.toSet())
        assertEquals(TileMath.countFor(plan.box, 0..12), plan.tileCount.toLong())
        assertTrue(plan.tileCount > 500)
    }

    @Test
    fun everyTileOfTheBoxIsPlannedExactlyOnce() {
        val plan = BoxPlanner.planWide(viewport, Random(2))
        val expected = TileMath.enumerate(plan.box, plan.zooms)
        assertEquals(expected.size, plan.tiles.size)
        assertEquals(expected.toSet(), plan.tiles.toSet())
    }

    @Test
    fun tilesAreInShuffledOrder() {
        val plan = BoxPlanner.planWide(viewport, Random(3))
        val ordered = TileMath.enumerate(plan.box, plan.zooms)
        assertNotEquals(ordered, plan.tiles)
        assertFalse(plan.tiles.map { it.z } == plan.tiles.map { it.z }.sorted())
    }

    @Test
    fun sameSeedGivesSameOrderAndDifferentSeedGivesAnotherOrder() {
        val a = BoxPlanner.planWide(viewport, Random(7)).tiles
        val b = BoxPlanner.planWide(viewport, Random(7)).tiles
        val c = BoxPlanner.planWide(viewport, Random(8)).tiles
        assertEquals(a, b)
        assertNotEquals(a, c)
    }

    @Test
    fun firstWideBoxFromACoarsePositionRevealsOnlyTheGridBox() {
        val plan = BoxPlanner.planWideAround(lat = 10.3, lon = 20.6, random = Random(1))
        assertEquals(2.0, plan.box.north - plan.box.south)
        assertEquals(2.0, plan.box.east - plan.box.west)
        assertTrue(plan.box.contains(10.3, 20.6))
        assertFalse(plan.key.contains("10.3"))
        assertFalse(plan.key.contains("20.6"))
    }

    @Test
    fun keyNamesKindBoxAndZoomRange() {
        val plan = BoxPlanner.planWide(viewport, Random(1))
        assertEquals("tiles_box:10.0:20.0:12.0:22.0:z0-12", plan.key)
    }

    @Test
    fun otherGridsCanPlanAnAlreadySnappedBox() {
        val box = GeoBox(south = 10.0, west = 20.0, north = 10.5, east = 20.5)
        val plan = BoxPlanner.planSnapped(BoxKind.AutoBox, box, 0..16, Random(1))
        assertEquals(BoxKind.AutoBox, plan.kind)
        assertEquals("auto_box", plan.kind.dbValue)
        assertEquals(0..16, plan.zooms)
        assertEquals(TileMath.countFor(box, 0..16), plan.tileCount.toLong())
    }
}
