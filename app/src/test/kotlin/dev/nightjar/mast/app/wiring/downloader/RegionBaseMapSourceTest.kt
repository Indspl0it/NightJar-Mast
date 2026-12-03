package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.downloader.legacy.LegacyBox
import dev.nightjar.mast.downloader.regions.RegionFileRef
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.store.api.MapRegionRow
import java.io.File
import org.junit.Test

class RegionBaseMapSourceTest {

    private val template = """
        {"version":8,"sources":{"base":{"type":"vector"}},
         "layers":[{"id":"background","type":"background","paint":{"background-color":"@bg"}},
                   {"id":"water","type":"fill","source":"base","source-layer":"water","paint":{"fill-color":"@water"}}]}
    """.trimIndent()

    private fun row(id: String, state: String) = MapRegionRow(
        id = id, build = "20261201", name = id, country = "XX", west = 1.0, south = 2.0, east = 3.0, north = 4.0,
        bytes = 1_000L, sha256 = "0".repeat(64), state = state, createdMs = 1L, fileName = "20261201.pmtiles",
    )

    private fun ref(id: String) = RegionFileRef(id, "20261201", File("/data/map-regions/$id/20261201.pmtiles"))

    private fun oldBox(id: Long) = LegacyBox(
        id = id, box = GeoBox(south = 0.0, west = 0.0, north = 1.0, east = 1.0), minZoom = 6, maxZoom = 14,
        sizeBytes = 1L, file = File("/data/tiles/box-$id.mbtiles"), readable = true,
    )

    private fun map(
        rows: List<MapRegionRow>,
        refs: List<RegionFileRef>,
        boxes: List<LegacyBox> = emptyList(),
    ) = RegionBaseMapSource.baseMapOf(rows, refs, boxes, boxes.map { it.file }, { template }, { template })

    @Test
    fun noCompleteFileAndNoBoxGiveNoBaseMap() {
        assertThat(map(listOf(row("aa", MapRegionRow.STATE_PENDING)), emptyList())).isNull()
    }

    @Test
    fun aCompleteRegionFileGivesAPmtilesOnlyStyleWithNoNetworkUrl() {
        val map = map(listOf(row("aa", MapRegionRow.STATE_COMPLETE)), listOf(ref("aa")))!!
        assertThat(map.style).contains("pmtiles://file:///")
        assertThat(map.style).contains("map-regions/aa/20261201.pmtiles")
        assertThat(map.style).doesNotContain("http")
        assertThat(map.style).doesNotContain("mbtiles")
        assertThat(map.style).contains("\"@water\"")
        assertThat(map.legacySources).isFalse()
        assertThat(map.areas.single().id).isEqualTo(RegionAreaIds.of("aa"))
        assertThat(map.areas.single().zooms).isEqualTo(0..RegionBaseMapSource.REGION_MAX_ZOOM)
    }

    @Test
    fun anOldBoxDrawsUntilARegionCoversItAndTheRegionDrawsOnTop() {
        val both = map(
            listOf(row("aa", MapRegionRow.STATE_COMPLETE)),
            listOf(ref("aa")),
            listOf(oldBox(3)),
        )!!
        assertThat(both.legacySources).isTrue()
        assertThat(both.style).contains("mbtiles:///")
        assertThat(both.style).contains("tiles/box-3.mbtiles")
        assertThat(both.style).contains("map-regions/aa/20261201.pmtiles")
        // The region layers come after the box layers, so the region draws on top.
        assertThat(both.style.indexOf("water-box0")).isLessThan(both.style.indexOf("water-region0"))
        assertThat(both.areas.map { it.id }.max()).isEqualTo(RegionAreaIds.of("aa"))

        val boxOnly = map(emptyList(), emptyList(), listOf(oldBox(3)))!!
        assertThat(boxOnly.style).doesNotContain("pmtiles")
        assertThat(boxOnly.areas.single().id).isEqualTo(3L)
    }

    @Test
    fun aRegionWithoutACompleteRowOrFileIsLeftOut() {
        val map = map(
            listOf(row("aa", MapRegionRow.STATE_COMPLETE), row("bb", MapRegionRow.STATE_PENDING)),
            listOf(ref("aa"), ref("bb")),
        )!!
        assertThat(map.areas.map { it.id }).containsExactly(RegionAreaIds.of("aa"))
    }
}
