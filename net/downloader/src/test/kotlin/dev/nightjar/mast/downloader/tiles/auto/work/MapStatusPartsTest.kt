package dev.nightjar.mast.downloader.tiles.auto.work

import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MapStatusPartsTest {

    @Test
    fun `the storage need counts the tiles not stored yet at the high tile size`() {
        assertEquals(90L * BoxPlanner.HIGH_BYTES_PER_TILE, AutoMapController.storageNeed(totalTiles = 100, doneTiles = 10))
    }

    @Test
    fun `the storage need is never 0, also when the count is off`() {
        assertEquals(BoxPlanner.HIGH_BYTES_PER_TILE, AutoMapController.storageNeed(totalTiles = 10, doneTiles = 10))
        assertEquals(BoxPlanner.HIGH_BYTES_PER_TILE, AutoMapController.storageNeed(totalTiles = 0, doneTiles = 5))
    }

    @Test
    fun `a storage status of 0 bytes is refused`() {
        assertFailsWith<IllegalArgumentException> { AutoMapStatus.NeedsStorage(0) }
    }

    @Test
    fun `the centre label names the middle of the box in grid values`() {
        assertEquals("12°N 77°E", GridLabel.centre(GeoBox(south = 11.5, west = 76.5, north = 12.5, east = 77.5)))
        assertEquals("33.5°S 70.5°W", GridLabel.centre(GeoBox(south = -34.0, west = -71.0, north = -33.0, east = -70.0)))
    }
}
