package dev.nightjar.mast.downloader.tiles.plan

import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BoxPlannerCircleTest {

    private fun tilesOf(part: BoxPlanner.Part): Long =
        if (CircleArea.isCircleBox(part.box)) {
            TileMath.countCircle(part.box, part.zooms)
        } else {
            TileMath.countFor(part.box, part.zooms)
        }

    @Test
    fun aCircleBoxIsPlannedWithTheTilesOfItsCircleOnly() {
        val box = CircleArea.boundsAround(12.9, 40.5)

        val plan = BoxPlanner.planArea(BoxKind.AutoBox, box, 8..12, Random(1))

        assertEquals(TileMath.countCircle(box, 8..12).toInt(), plan.tileCount)
        assertTrue(plan.tileCount < TileMath.countFor(box, 8..12))
        assertEquals(TileMath.enumerateCircle(box, 8..12).toSet(), plan.tiles.toSet())
    }

    @Test
    fun aPlainAutomaticBoxIsPlannedWithEveryTileOfItsRectangle() {
        val box = GeoBox(south = 10.0, west = 20.0, north = 10.5, east = 20.5)

        val plan = BoxPlanner.planArea(BoxKind.AutoBox, box, 0..9, Random(1))

        assertEquals(TileMath.countFor(box, 0..9).toInt(), plan.tileCount)
    }

    @Test
    fun aWideBoxKeepsAllItsTilesEvenWhenItsEdgesLookLikeACircle() {
        val box = CircleArea.boundsAround(12.9, 40.5)

        val plan = BoxPlanner.planArea(BoxKind.TilesBox, box, 10..11, Random(1))

        assertEquals(TileMath.countFor(box, 10..11).toInt(), plan.tileCount)
    }

    @Test
    fun theSameBoxIsPlannedAgainWithTheSameTiles() {
        val box = CircleArea.boundsAround(12.9, 40.5)

        val a = BoxPlanner.planArea(BoxKind.AutoBox, box, 0..14, Random(1))
        val b = BoxPlanner.planArea(BoxKind.AutoBox, box, 0..14, Random(2))

        assertEquals(a.tiles.toSet(), b.tiles.toSet())
        assertEquals(a.tileCount, b.tileCount)
    }

    @Test
    fun aCircleNearTheEquatorIsOneDownloadForTheWholeZoomRange() {
        val box = CircleArea.boundsAround(12.9, 40.5)

        val parts = BoxPlanner.splitCircle(box, CircleArea.ZOOMS)

        assertEquals(listOf(BoxPlanner.Part(box, 0..14)), parts)
        assertTrue(tilesOf(parts.single()) <= BoxPlanner.MAX_TILES_PER_DOWNLOAD)
    }

    @Test
    fun aCircleThatIsTooLargeForOneDownloadSplitsByZoomBands() {
        // About 31 degrees north the whole range is just above the limit of 3000 tiles.
        val box = CircleArea.boundsAround(35.0, 10.0)

        val parts = BoxPlanner.splitCircle(box, CircleArea.ZOOMS)

        assertTrue(parts.size >= 2, "got $parts")
        assertEquals(0, parts.first().zooms.first)
        assertEquals(14, parts.last().zooms.last)
        assertCoversEveryZoomOnce(parts)
        for (part in parts) {
            assertTrue(tilesOf(part) <= BoxPlanner.MAX_TILES_PER_DOWNLOAD, "$part has ${tilesOf(part)} tiles")
        }
    }

    @Test
    fun aLevelThatAloneIsTooLargeSplitsByAreaIntoRectangles() {
        val box = CircleArea.boundsAround(60.0, 10.0)

        val parts = BoxPlanner.splitCircle(box, CircleArea.ZOOMS)

        assertTrue(parts.size > 2, "got ${parts.size} parts")
        assertCoversEveryZoomOnce(parts)
        for (part in parts) {
            assertTrue(tilesOf(part) <= BoxPlanner.MAX_TILES_PER_DOWNLOAD, "$part has ${tilesOf(part)} tiles")
        }
        // The first band keeps the whole circle; the rectangles cover the bounding box of the top zoom.
        assertEquals(box, parts.first().box)
        val top = parts.filter { it.zooms.last == 14 && it.zooms.first == 14 }
        assertTrue(top.size >= 2)
        assertTrue(top.all { it.box != box })
    }

    @Test
    fun aBoxThatIsNotACircleSplitsLikeAnyRectangle() {
        val box = GeoBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)

        assertEquals(
            BoxPlanner.splitForDownload(box, 0..12),
            BoxPlanner.splitCircle(box, 0..12),
        )
    }

    private fun assertCoversEveryZoomOnce(parts: List<BoxPlanner.Part>) {
        // Parts of one zoom level may be several rectangles; the zoom levels of the full-box parts do not overlap.
        val full = parts.filter { it.box == parts.first().box }
        val zooms = full.flatMap { it.zooms.toList() }
        assertEquals(zooms.size, zooms.toSet().size, "a zoom level is in two full-box parts")
        for (z in CircleArea.ZOOMS) {
            assertTrue(parts.any { z in it.zooms }, "zoom $z is in no part")
        }
    }
}
