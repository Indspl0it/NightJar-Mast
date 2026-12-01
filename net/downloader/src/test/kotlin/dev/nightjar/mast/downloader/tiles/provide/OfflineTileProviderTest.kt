package dev.nightjar.mast.downloader.tiles.provide

import dev.nightjar.mast.downloader.tiles.fetch.TileFetchJob
import dev.nightjar.mast.downloader.tiles.plan.BoxKind
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.fake.FakeDataPackDao
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineTileProviderTest {

    private lateinit var dir: File
    private val dao = FakeDataPackDao()
    private var now = DAY * 1_000
    private lateinit var provider: OfflineTileProvider

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("tiles").toFile()
        provider = OfflineTileProvider(dao, dir) { now }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private suspend fun box(state: String, lastUsed: Long? = null, kind: String = "wide", south: Double = 12.0): Long {
        val id = dao.insertBox(
            TileBoxRow(
                west = 77.0, south = south, east = 79.0, north = south + 2.0, zmin = 0, zmax = 12, kind = kind,
                tileCount = 100, doneCount = if (state == "complete") 100 else 10, state = state,
                createdMs = now - DAY, lastUsedMs = lastUsed,
            ),
        )
        File(dir, "box-$id.mbtiles").writeBytes(ByteArray(8))
        return id
    }

    @Test
    fun coversOnlyCompleteBoxesInsideTheirZoomRange() = runTest {
        box("complete")
        box("fetching", south = 40.0)
        val boxes = provider.boxes().first()

        assertTrue(provider.covers(boxes, lat = 13.0, lon = 78.0, zoom = 10))
        assertFalse(provider.covers(boxes, lat = 13.0, lon = 78.0, zoom = 14))
        assertFalse(provider.covers(boxes, lat = 41.0, lon = 78.0, zoom = 10))
        assertFalse(provider.covers(boxes, lat = 30.0, lon = 78.0, zoom = 10))
    }

    @Test
    fun givesTheFilesOfCompleteBoxesOnly() = runTest {
        val a = box("complete")
        box("failed", south = 20.0)
        val c = box("complete", kind = "auto", south = 30.0)
        val boxes = provider.boxes().first()

        assertEquals(listOf("box-$a.mbtiles", "box-$c.mbtiles"), provider.completeFiles(boxes).map { it.name })
        assertEquals(BoxKind.AutoBox, boxes.single { it.id == c }.kind)
    }

    @Test
    fun givesTheFilesOfBoxesThatHoldStoredTilesAlthoughTheyStillDownload() = runTest {
        val done = box("complete")
        val running = box("fetching", south = 20.0)
        val noProgress = dao.insertBox(
            TileBoxRow(
                west = 77.0, south = 30.0, east = 79.0, north = 32.0, zmin = 0, zmax = 12, kind = "auto",
                tileCount = 100, doneCount = 0, state = "planned", createdMs = now,
            ),
        )
        File(dir, "box-$noProgress.mbtiles").writeBytes(ByteArray(8))
        val noFile = dao.insertBox(
            TileBoxRow(
                west = 77.0, south = 40.0, east = 79.0, north = 42.0, zmin = 0, zmax = 12, kind = "auto",
                tileCount = 100, doneCount = 20, state = "fetching", createdMs = now,
            ),
        )
        val limit = box("partial", south = 50.0)
        val boxes = provider.boxes().first()

        assertEquals(
            listOf("box-$done.mbtiles", "box-$running.mbtiles", "box-$limit.mbtiles"),
            provider.readableFiles(boxes).map { it.name },
        )
        assertFalse(boxes.single { it.id == noProgress }.readable)
        assertTrue(boxes.single { it.id == noFile }.readable)
        // A box that is not complete is not a covered area for the download planner.
        assertFalse(provider.covers(boxes, lat = 21.0, lon = 78.0, zoom = 10))
    }

    @Test
    fun deleteAlsoRemovesTheLogFilesOfTheWriteAheadLog() = runTest {
        val id = box("fetching")
        val file = File(dir, "box-$id.mbtiles")
        val wal = File(file.path + "-wal").apply { writeBytes(ByteArray(1)) }
        val shm = File(file.path + "-shm").apply { writeBytes(ByteArray(1)) }

        assertTrue(provider.delete(id))

        assertFalse(file.exists() || wal.exists() || shm.exists())
    }

    @Test
    fun theDownloadOfferIsTheSnappedGridBox() {
        val offer = provider.enclosingBox(13.37, 63.41)
        assertTrue(offer.contains(13.37, 63.41))
        assertEquals(0.0, offer.south % 1.0)
        assertEquals(0.0, offer.west % 1.0)
        assertTrue(offer.north - offer.south >= 2.0 && offer.east - offer.west >= 2.0)
    }

    @Test
    fun marksBoxesUnusedFor180DaysAsStale() = runTest {
        val old = box("complete", lastUsed = now - 181 * DAY)
        val fresh = box("complete", lastUsed = now - 10 * DAY, south = 20.0)
        val boxes = provider.boxes().first().associateBy { it.id }

        assertTrue(boxes.getValue(old).staleForRemoval)
        assertFalse(boxes.getValue(fresh).staleForRemoval)

        assertTrue(provider.markUsed(old))
        assertFalse(provider.boxes().first().single { it.id == old }.staleForRemoval)
        assertFalse(provider.markUsed(999))
    }

    @Test
    fun deleteRemovesTheFileThePacksAndTheRow() = runTest {
        val id = box("complete")
        dao.insertPack(
            DataPackRow(
                kind = "tiles_box",
                packKey = TileFetchJob.packKey(id),
                version = 1,
                sha256 = "0".repeat(64),
                sizeBytes = 8,
                path = File(dir, "box-$id.mbtiles").path,
                state = "active",
                installedMs = now,
            ),
        )

        assertTrue(provider.delete(id))

        assertFalse(File(dir, "box-$id.mbtiles").exists())
        assertNull(dao.box(id))
        assertTrue(dao.packs(TileFetchJob.packKey(id)).isEmpty())
        assertFalse(provider.delete(id))
    }

    @Test
    fun theStyleReadsOnlyLocalFiles() {
        val files = listOf(File(dir, "box-1.mbtiles"), File(dir, "box-2.mbtiles"))
        val out = LocalStyle.rewrite(TEMPLATE, files, glyphs = "asset://fonts/{fontstack}/{range}.pbf", sprite = null)
        val style = Json.parseToJsonElement(out).jsonObject

        val sources = style.getValue("sources").jsonObject
        assertEquals(setOf("openmaptiles-box0", "openmaptiles-box1", "local"), sources.keys)
        assertTrue(
            sources.getValue(
                "openmaptiles-box0",
            ).jsonObject.getValue("url").jsonPrimitive.content.startsWith("mbtiles:///"),
        )
        val layers = style.getValue("layers").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }
        assertEquals(listOf("background", "water-box0", "water-box1", "pins"), layers)
        assertFalse(out.contains("http://") || out.contains("https://"))
        assertFalse(style.containsKey("sprite"))
    }

    @Test
    fun withoutBoxesOnlyTheBackgroundStays() {
        val out = LocalStyle.rewrite(TEMPLATE, emptyList(), glyphs = "asset://fonts/{fontstack}/{range}.pbf")
        val layers = Json.parseToJsonElement(out).jsonObject.getValue("layers") as JsonArray
        assertEquals(
            listOf("background", "pins"),
            layers.map {
                (it as JsonObject).getValue("id").jsonPrimitive.content
            },
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNetworkGlyphUrlIsRefused() {
        LocalStyle.rewrite(TEMPLATE, emptyList(), glyphs = "https://example.invalid/{fontstack}/{range}.pbf")
    }

    private fun withFaces(faces: String): String =
        TEMPLATE.replaceFirst("\"version\": 8,", "\"version\": 8,\n\"font-faces\": $faces,")

    private fun facesOf(style: String): JsonObject? =
        Json.parseToJsonElement(style).jsonObject["font-faces"] as? JsonObject

    @Test
    fun aFontFaceWithANetworkUrlIsDropped() {
        val template = withFaces(
            """{ "Noto Sans Regular": [
                 { "url": "https://example.invalid/a.ttf", "unicode-range": ["U+0900-097F"] },
                 { "url": "file:///system/fonts/B.ttf", "unicode-range": ["U+0B80-0BFF"] } ],
               "Other": "http://example.invalid/c.ttf" }""",
        )

        val faces = facesOf(LocalStyle.rewrite(template, emptyList(), glyphs = "asset://fonts/{fontstack}/{range}.pbf"))

        assertEquals(setOf("Noto Sans Regular"), faces?.keys)
        val kept = faces?.getValue("Noto Sans Regular") as JsonArray
        assertEquals(listOf("file:///system/fonts/B.ttf"), kept.map { it.jsonObject.getValue("url").jsonPrimitive.content })
    }

    @Test
    fun localFontFacesStayAndAFontWithNoLocalFaceLeavesNoKey() {
        val local = withFaces("""{ "Noto Sans Regular": [ { "url": "asset://fonts/a.ttf" } ] }""")
        assertEquals(
            setOf("Noto Sans Regular"),
            facesOf(LocalStyle.rewrite(local, emptyList(), glyphs = "asset://g/{fontstack}/{range}.pbf"))?.keys,
        )

        val network = withFaces("""{ "Noto Sans Regular": [ { "url": "https://example.invalid/a.ttf" } ] }""")
        assertNull(facesOf(LocalStyle.rewrite(network, emptyList(), glyphs = "asset://g/{fontstack}/{range}.pbf")))
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000

        val TEMPLATE = """
            {
              "version": 8,
              "glyphs": "https://tiles.example.invalid/fonts/{fontstack}/{range}.pbf",
              "sprite": "https://tiles.example.invalid/sprites/basic",
              "sources": {
                "openmaptiles": { "type": "vector", "url": "https://tiles.example.invalid/planet" },
                "hillshade": { "type": "raster", "tiles": ["https://tiles.example.invalid/hill/{z}/{x}/{y}.png"] },
                "local": { "type": "geojson", "data": { "type": "FeatureCollection", "features": [] } }
              },
              "layers": [
                { "id": "background", "type": "background" },
                { "id": "water", "type": "fill", "source": "openmaptiles", "source-layer": "water" },
                { "id": "hills", "type": "raster", "source": "hillshade" },
                { "id": "pins", "type": "circle", "source": "local" }
              ]
            }
        """.trimIndent()
    }
}
