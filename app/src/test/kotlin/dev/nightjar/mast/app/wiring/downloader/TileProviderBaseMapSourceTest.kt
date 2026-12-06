package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.CircleArea
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.provide.StoredBox
import java.io.File
import org.junit.Test

class TileProviderBaseMapSourceTest {

    private val template = """
        {"version":8,"sources":{"base":{"type":"vector"}},
         "layers":[{"id":"background","type":"background","paint":{"background-color":"@bg"}},
                   {"id":"water","type":"fill","source":"base","source-layer":"water","paint":{"fill-color":"@water"}}]}
    """.trimIndent()

    private fun box(id: Long, state: String) = StoredBox(
        id = id,
        kind = BoxKind.TilesBox,
        box = GeoBox(south = 10.0, west = 20.0, north = 11.0, east = 21.0),
        zooms = 6..14,
        state = state,
        doneTiles = 1,
        totalTiles = 1,
        sizeBytes = 1,
        lastUsedMs = null,
        file = File("/data/tiles/box-$id.mbtiles"),
        staleForRemoval = false,
    )

    @Test
    fun noCompleteFileGivesNoBaseMap() {
        assertThat(TileProviderBaseMapSource.baseMapOf(listOf(box(1, "running")), emptyList()) { template }).isNull()
    }

    @Test
    fun completeBoxesGiveALocalStyleAndTheirAreas() {
        val complete = box(2, TileFetchJob.STATE_COMPLETE)
        val map = TileProviderBaseMapSource.baseMapOf(listOf(box(1, "running"), complete), listOf(complete.file)) { template }
        assertThat(map).isNotNull()
        assertThat(map!!.areas.map { it.id }).containsExactly(2L)
        assertThat(map.areas.single().zooms).isEqualTo(6..14)
        // The absolute path differs between hosts; the scheme and the file name do not.
        assertThat(map.style).contains("mbtiles:///")
        assertThat(map.style).contains("box-2.mbtiles")
        assertThat(map.style).doesNotContain("http")
        assertThat(map.style).contains("\"@water\"")
        assertThat(map.areas.single().circle).isNull()
    }

    @Test
    fun anAutomaticCircleBoxGivesACircleAreaAndEveryOtherBoxGivesAPlainArea() {
        val ring = CircleArea.boundsAround(12.9, 40.5)
        val circle = box(3, TileFetchJob.STATE_COMPLETE).copy(kind = BoxKind.AutoBox, box = ring, zooms = 0..14)
        val block = box(4, TileFetchJob.STATE_COMPLETE).copy(kind = BoxKind.AutoBox)
        val wide = box(5, TileFetchJob.STATE_COMPLETE).copy(kind = BoxKind.TilesBox, box = ring)

        val map = TileProviderBaseMapSource.baseMapOf(
            listOf(circle, block, wide),
            listOf(circle.file, block.file, wide.file),
        ) { template }!!

        val byId = map.areas.associateBy { it.id }
        assertThat(byId.getValue(3L).circle?.radiusKm).isEqualTo(CircleArea.PLAN_RADIUS_KM)
        assertThat(byId.getValue(3L).circle?.latitude).isWithin(1e-9).of(12.875)
        assertThat(byId.getValue(4L).circle).isNull()
        assertThat(byId.getValue(5L).circle).isNull()
    }

    @Test
    fun aBoxThatStillDownloadsIsDrawnWithItsStoredTilesAndChangesTheStyleWithProgress() {
        val running = box(7, TileFetchJob.STATE_FETCHING).copy(doneTiles = 50, totalTiles = 500)
        val later = running.copy(doneTiles = 100)

        val first = TileProviderBaseMapSource.baseMapOf(listOf(running), listOf(running.file)) { template }
        val second = TileProviderBaseMapSource.baseMapOf(listOf(later), listOf(later.file)) { template }

        assertThat(first).isNotNull()
        assertThat(first!!.areas.map { it.id }).containsExactly(7L)
        assertThat(first.style).contains("box-7.mbtiles")
        assertThat(second!!.style).isNotEqualTo(first.style)
    }

    @Test
    fun aBoxWithNoStoredTilesIsNotDrawn() {
        val waiting = box(8, "planned").copy(doneTiles = 0)
        assertThat(TileProviderBaseMapSource.baseMapOf(listOf(waiting), listOf(waiting.file)) { template }).isNull()
    }
}
