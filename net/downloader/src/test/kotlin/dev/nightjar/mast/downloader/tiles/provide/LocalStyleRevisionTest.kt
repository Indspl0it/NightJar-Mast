package dev.nightjar.mast.downloader.tiles.provide

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalStyleRevisionTest {

    private val template = """
        {"version":8,"metadata":{"keep":"yes"},"sources":{"base":{"type":"vector"}},
         "layers":[{"id":"water","type":"fill","source":"base","source-layer":"water"}]}
    """.trimIndent()

    private val files = listOf(File("/data/tiles/box-1.mbtiles"), File("/data/tiles/box-2.mbtiles"))
    private val glyphs = "asset://map/glyphs/{fontstack}/{range}.pbf"

    private fun metadata(style: String) = Json.parseToJsonElement(style).jsonObject["metadata"]?.jsonObject

    @Test
    fun aBoxThatStillDownloadsGetsAPartialSourceLikeAnyOtherBox() {
        val style = LocalStyle.rewrite(template, files, glyphs, revisions = mapOf(files[0] to 40L))

        assertTrue(style.contains("box-1.mbtiles") && style.contains("box-2.mbtiles"))
        assertFalse(style.contains("http"))
    }

    @Test
    fun theRevisionChangesTheStyleTextSoTheMapLoadsTheNewTiles() {
        val first = LocalStyle.rewrite(template, files, glyphs, revisions = mapOf(files[1] to 50L))
        val second = LocalStyle.rewrite(template, files, glyphs, revisions = mapOf(files[1] to 100L))

        assertNotEquals(first, second)
        // One revision for each source whose box still downloads, keyed by the source id.
        val revisions = metadata(first)?.get(LocalStyle.REVISION_KEY)?.jsonObject
        assertEquals(setOf("base-box1"), revisions?.keys)
        assertEquals("50", revisions?.get("base-box1")?.jsonPrimitive?.content)
        assertEquals("yes", metadata(second)?.get("keep")?.jsonPrimitive?.content)
    }

    @Test
    fun withNoRevisionTheStyleIsTheSameAsBefore() {
        val plain = LocalStyle.rewrite(template, files, glyphs)

        assertNull(metadata(plain)?.get(LocalStyle.REVISION_KEY))
        assertEquals(plain, LocalStyle.rewrite(template, files, glyphs, revisions = emptyMap()))
    }
}
