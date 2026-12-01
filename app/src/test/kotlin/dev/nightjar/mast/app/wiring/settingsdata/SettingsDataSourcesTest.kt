package dev.nightjar.mast.app.wiring.settingsdata

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.recorder.budget.StorageUsage
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.ui.settings.data.StorageKind
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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

    private fun box(state: String, city: String?, bytes: Long) = TileBoxRow(
        west = 1.0, south = 2.0, east = 3.0, north = 4.0, zmin = 1, zmax = 2, kind = if (city == null) "wide" else "city",
        cityKey = city, tileCount = 10, bytes = bytes, state = state, createdMs = 5L,
    )

    @Test
    fun regionsAreTheDownloadedBoxesOnly() = runTest {
        val source = StoreMapRegionSource(
            flowOf(listOf(box("complete", "Northvale", 900L), box("planned", null, 0L), box("complete", null, 100L))),
        )
        val regions = source.regions.first()
        assertThat(regions.map { it.name }).containsExactly("Northvale", "2.0,1.0 to 4.0,3.0").inOrder()
        assertThat(regions.sumOf { it.bytes }).isEqualTo(1_000L)
    }
}
