package dev.nightjar.mast.downloader.legacy

import dev.nightjar.mast.downloader.regions.ManifestResult
import dev.nightjar.mast.downloader.regions.RegionManifest
import dev.nightjar.mast.downloader.regions.TestManifests
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyTileBoxesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val dao = FakeDataPackDao()
    private val dir by lazy { folder.newFolder("tiles") }
    private val boxes by lazy { LegacyTileBoxes(dao, dir) }

    private val region = TestManifests.region("aa", listOf(0.0, 0.0, 10.0, 10.0)).let { r ->
        val (bytes, signature) = TestManifests.signed(TestManifests.manifestJson(listOf(r)))
        val manifest = assertIs<ManifestResult.Valid>(RegionManifest.parse(bytes, signature, TestManifests.keyPair.public)).manifest
        manifest.regions.single()
    }

    private fun row(west: Double, south: Double, east: Double, north: Double, state: String = "complete", done: Int = 10) =
        TileBoxRow(
            west = west, south = south, east = east, north = north, zmin = 6, zmax = 14, kind = "wide",
            tileCount = 10, doneCount = done, bytes = 100L, state = state, createdMs = 1L,
        )

    private suspend fun add(row: TileBoxRow): Long = dao.insertBox(row).also {
        File(dir, "box-$it.mbtiles").writeBytes(ByteArray(5))
        File(dir, "box-$it.mbtiles-wal").writeBytes(ByteArray(1))
    }

    @Test
    fun aBoxIsReadableWhenCompleteOrPartialOrHoldsTilesAndNotWhenItIsOnlyPlanned(): Unit = runBlocking {
        add(row(1.0, 1.0, 2.0, 2.0, state = "complete"))
        add(row(1.0, 1.0, 2.0, 2.0, state = "fetching", done = 3))
        add(row(1.0, 1.0, 2.0, 2.0, state = "planned", done = 0))

        val list = boxes.boxes().first()

        assertEquals(listOf(true, true, false), list.map { it.readable })
        assertEquals(listOf(6), list.map { it.minZoom }.distinct())
        assertEquals(2, boxes.readableFiles(list).size)
    }

    @Test
    fun aBoxThatTheRegionHoldsWholeIsDeletedWithItsFilesAndPackRows(): Unit = runBlocking {
        val id = add(row(2.0, 2.0, 4.0, 4.0))
        dao.insertPack(
            DataPackRow(
                kind = "tiles_box", packKey = LegacyTileBoxes.packKey(id), version = 1, sha256 = "0".repeat(64),
                sizeBytes = 1L, path = "box-$id.mbtiles", state = "active", installedMs = 1L,
            ),
        )

        val removed = boxes.deleteCoveredBy(listOf(region))

        assertEquals(listOf(id), removed)
        assertNull(dao.box(id))
        assertFalse(File(dir, "box-$id.mbtiles").exists())
        assertFalse(File(dir, "box-$id.mbtiles-wal").exists())
        assertTrue(dao.packs(LegacyTileBoxes.packKey(id)).isEmpty())
    }

    @Test
    fun aBoxThatCrossesTheEdgeOfTheRegionOrLiesOutsideStaysAndNoRegionDeletesNothing(): Unit = runBlocking {
        val crossing = add(row(8.0, 8.0, 12.0, 12.0))
        val outside = add(row(20.0, 20.0, 21.0, 21.0))

        assertTrue(boxes.deleteCoveredBy(listOf(region)).isEmpty())
        assertTrue(boxes.deleteCoveredBy(emptyList()).isEmpty())

        assertNotNull(dao.box(crossing))
        assertNotNull(dao.box(outside))
    }

    @Test
    fun deletingABoxThatDoesNotExistGivesFalse(): Unit = runBlocking {
        assertFalse(boxes.delete(99L))
    }
}
