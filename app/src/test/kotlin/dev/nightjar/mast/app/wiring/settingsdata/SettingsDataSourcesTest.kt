package dev.nightjar.mast.app.wiring.settingsdata

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.recorder.budget.StorageUsage
import dev.nightjar.mast.downloader.legacy.LegacyBox
import dev.nightjar.mast.downloader.regions.RegionStatus
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.ui.settings.data.MapRegionState
import dev.nightjar.mast.ui.settings.data.StorageKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsDataSourcesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class Storage(val usage: (List<String>) -> StorageUsage) : RecorderStorage {
        override suspend fun usage(tables: List<String>): StorageUsage = usage.invoke(tables)
        override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long = 0L
        override suspend fun pinnedBytes(): Long = 0L
    }

    @Test
    fun breakdownAddsTheSliceFilesToCapturesAndKeepsTheOldestTime() = runTest {
        val slices = folder.newFolder("slices")
        File(slices, "a.bin").writeBytes(ByteArray(300))
        File(slices, "b.bin").writeBytes(ByteArray(200))
        val storage = Storage { tables ->
            when {
                "events" in tables -> StorageUsage(1_000L, 50L)
                "raw_frames" in tables -> StorageUsage(100L, null)
                "cells" in tables -> StorageUsage(10L, 80L)
                else -> StorageUsage(5L, 90L)
            }
        }
        val detail = StoreHistoryBreakdown(storage, { slices }, Dispatchers.Unconfined).detail()!!
        assertThat(detail.parts.first { it.kind == StorageKind.CAPTURES }.bytes).isEqualTo(600L)
        assertThat(detail.parts.first { it.kind == StorageKind.EVENTS_AND_INCIDENTS }.bytes).isEqualTo(1_000L)
        assertThat(detail.sinceMs).isEqualTo(50L)
    }

    @Test
    fun anUnreadablePartIsLeftOutNeverZero() = runTest {
        val slices = folder.newFolder("slices")
        val storage = Storage { tables ->
            if ("cells" in tables) throw IllegalStateException("closed") else StorageUsage(7L, null)
        }
        val detail = StoreHistoryBreakdown(storage, { slices }, Dispatchers.Unconfined).detail()!!
        assertThat(detail.parts.map { it.kind }).doesNotContain(StorageKind.CELLS)
        assertThat(detail.parts).hasSize(3)
    }

    @Test
    fun noReadablePartGivesNoDetail() = runTest {
        val storage = Storage { throw IllegalStateException("closed") }
        val missing = File(folder.root, "none")
        val detail = StoreHistoryBreakdown(storage, { missing }, Dispatchers.Unconfined).detail()
        assertThat(detail).isNull()
    }

    private fun row(id: String, build: String, state: String, bytes: Long = 1_000L, done: Long = 0L) = MapRegionRow(
        id = id, build = build, name = id.uppercase(), country = "XX", west = 1.0, south = 2.0, east = 3.0, north = 4.0,
        bytes = bytes, doneBytes = done, sha256 = "0".repeat(64), state = state, createdMs = 5L, fileName = "$build.pmtiles",
    )

    private fun oldBox(id: Long, readable: Boolean = true) = LegacyBox(
        id = id, box = GeoBox(south = 2.0, west = 1.0, north = 4.0, east = 3.0), minZoom = 1, maxZoom = 2,
        sizeBytes = 100L, file = File("box-$id.mbtiles"), readable = readable,
    )

    @Test
    fun aRegionShowsOnceWithItsCompleteBuildAndTheProgressOfTheNewBuild() {
        val rows = listOf(
            row("aa", "1", MapRegionRow.STATE_COMPLETE, bytes = 900L),
            row("aa", "2", MapRegionRow.STATE_PENDING, bytes = 1_000L, done = 500L),
            row("bb", "1", MapRegionRow.STATE_PENDING, bytes = 1_000L, done = 250L),
        )
        val shown = StoreMapRegionSource.regionsOf(rows, RegionStatus.Idle, emptyList())
        assertThat(shown.map { it.id }).containsExactly("aa", "bb").inOrder()
        assertThat(shown[0].state).isEqualTo(MapRegionState.READY)
        assertThat(shown[0].bytes).isEqualTo(900L)
        assertThat(shown[1].state).isEqualTo(MapRegionState.WAITING)
        assertThat(shown[1].percent).isEqualTo(25)
    }

    @Test
    fun theRegionThatDownloadsShowsItsProgressAndOldBoxesAreListedLastAndRemovable() {
        val rows = listOf(row("aa", "1", MapRegionRow.STATE_PENDING, bytes = 1_000L))
        val status = RegionStatus.Downloading("aa", "AA", doneBytes = 400L, totalBytes = 1_000L)
        val shown = StoreMapRegionSource.regionsOf(rows, status, listOf(oldBox(7), oldBox(8, readable = false)))
        assertThat(shown.map { it.state }).containsExactly(MapRegionState.DOWNLOADING, MapRegionState.OLD_BOX).inOrder()
        assertThat(shown[0].percent).isEqualTo(40)
        assertThat(shown[1].id).isEqualTo("box-7")
        assertThat(shown[1].name).isEqualTo("2.0,1.0 to 4.0,3.0")
    }

    @Test
    fun aFileThatFailedItsCheckShowsAsFailedNotAsWaitingForAConnection() {
        val rows = listOf(
            row("aa", "1", MapRegionRow.STATE_CORRUPT),
            row("bb", "1", MapRegionRow.STATE_CORRUPT),
            row("bb", "2", MapRegionRow.STATE_PENDING, done = 100L),
            row("cc", "1", MapRegionRow.STATE_COMPLETE),
            row("cc", "2", MapRegionRow.STATE_CORRUPT),
        )
        val shown = StoreMapRegionSource.regionsOf(rows, RegionStatus.Idle, emptyList()).associateBy { it.id }
        assertThat(shown.getValue("aa").state).isEqualTo(MapRegionState.FAILED_CHECK)
        assertThat(shown.getValue("bb").state).isEqualTo(MapRegionState.WAITING)
        assertThat(shown.getValue("cc").state).isEqualTo(MapRegionState.READY)
    }

    @Test
    fun noRowAndNoBoxGivesNoRegion() {
        assertThat(StoreMapRegionSource.regionsOf(emptyList(), RegionStatus.Idle, emptyList())).isEmpty()
        assertThat(StoreMapRegionSource.availableOf(null, emptyList())).isEmpty()
    }
}
