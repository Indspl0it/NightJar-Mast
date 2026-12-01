package dev.nightjar.mast.app.wiring.downloader

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.downloader.tiles.auto.work.AutoMapStatus
import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.provide.StoredBox
import java.io.File
import org.junit.Test

class DownloaderMapDataStatusFeedTest {

    // A synthetic box in the open sea, far from any real address.
    private fun box(id: Long, state: String, done: Int = 0, total: Int = 100) = StoredBox(
        id = id,
        kind = BoxKind.AutoBox,
        box = GeoBox(south = 0.0, west = -21.0, north = 1.0, east = -20.0),
        zooms = 0..14,
        state = state,
        doneTiles = done,
        totalTiles = total,
        sizeBytes = 0L,
        lastUsedMs = null,
        file = File("box-$id.mbtiles"),
        staleForRemoval = false,
    )

    @Test
    fun `a running download names the centre of its box and its progress`() {
        val status = mapDataStatusOf(
            AutoMapStatus.Downloading(boxId = 7, doneTiles = 25, totalTiles = 100),
            listOf(box(7, TileFetchJob.STATE_FETCHING, done = 25)),
            online = true,
        )
        assertThat(status).isEqualTo(MapDataStatus.Downloading("0.5°N 20.5°W", 25))
    }

    @Test
    fun `a download whose box is gone reads as not downloaded`() {
        val status = mapDataStatusOf(AutoMapStatus.Downloading(9, 1, 10), emptyList(), online = false)
        assertThat(status).isEqualTo(MapDataStatus.NotDownloaded(online = false))
    }

    @Test
    fun `a storage failure passes the needed bytes`() {
        assertThat(mapDataStatusOf(AutoMapStatus.NeedsStorage(4_000), emptyList(), online = true))
            .isEqualTo(MapDataStatus.NeedsStorage(4_000))
    }

    @Test
    fun `a source with no map is unavailable`() {
        assertThat(mapDataStatusOf(AutoMapStatus.SourceUnavailable, emptyList(), online = true))
            .isEqualTo(MapDataStatus.Unavailable)
    }

    @Test
    fun `waiting work tells whether the phone is online`() {
        assertThat(mapDataStatusOf(AutoMapStatus.Waiting, emptyList(), online = true)).isEqualTo(MapDataStatus.NotDownloaded(true))
        assertThat(mapDataStatusOf(AutoMapStatus.Waiting, emptyList(), online = false)).isEqualTo(MapDataStatus.NotDownloaded(false))
    }

    @Test
    fun `with no work left the data is ready only when a box can draw`() {
        val complete = box(1, TileFetchJob.STATE_COMPLETE, done = 100)
        val partial = box(2, TileFetchJob.STATE_PARTIAL, done = 40)
        assertThat(mapDataStatusOf(AutoMapStatus.Idle, listOf(complete), online = true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(AutoMapStatus.Idle, listOf(partial), online = true)).isEqualTo(MapDataStatus.Ready)
        assertThat(mapDataStatusOf(AutoMapStatus.Idle, emptyList(), online = true)).isEqualTo(MapDataStatus.NotDownloaded(true))
    }

    @Test
    fun `planned work that has not run yet is not ready`() {
        val boxes = listOf(box(1, TileFetchJob.STATE_COMPLETE, done = 100), box(2, TileFetchJob.STATE_PLANNED))
        assertThat(mapDataStatusOf(AutoMapStatus.Idle, boxes, online = false)).isEqualTo(MapDataStatus.NotDownloaded(false))
    }

    @Test
    fun `the progress stays from 0 to 100`() {
        assertThat(percentOf(5, 0)).isEqualTo(0)
        assertThat(percentOf(-3, 10)).isEqualTo(0)
        assertThat(percentOf(15, 10)).isEqualTo(100)
        assertThat(percentOf(Int.MAX_VALUE, Int.MAX_VALUE)).isEqualTo(100)
    }
}
