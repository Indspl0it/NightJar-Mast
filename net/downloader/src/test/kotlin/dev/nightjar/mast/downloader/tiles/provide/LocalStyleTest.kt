package dev.nightjar.mast.downloader.tiles.provide

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalStyleTest {

    private val regionTemplate = """
        {"version":8,"glyphs":"https://example.invalid/{fontstack}/{range}.pbf","sprite":"https://example.invalid/sprite",
         "sources":{
           "protomaps":{"type":"vector","url":"https://example.invalid/tiles.json","attribution":"x"},
           "overlay":{"type":"geojson","data":"https://example.invalid/data.json"},
           "inline":{"type":"geojson","data":{"type":"FeatureCollection","features":[]}}},
         "layers":[
           {"id":"background","type":"background","paint":{"background-color":"#000"}},
           {"id":"water","type":"fill","source":"protomaps","source-layer":"water"},
           {"id":"overlay","type":"line","source":"overlay"},
           {"id":"mark","type":"circle","source":"inline"}]}
    """.trimIndent()

    private val legacyTemplate = """
        {"version":8,"sources":{"openmaptiles":{"type":"vector","url":"https://example.invalid/old.json"}},
         "layers":[
           {"id":"background","type":"background","paint":{"background-color":"#111"}},
           {"id":"water","type":"fill","source":"openmaptiles","source-layer":"water"}]}
    """.trimIndent()

    private val glyphs = "asset://map/glyphs/{fontstack}/{range}.pbf"
    private val region = File("/data/map-regions/aa/20261201.pmtiles")
    private val region2 = File("/data/map-regions/bb/20261201.pmtiles")
    private val box = File("/data/tiles/box-7.mbtiles")

    private fun parse(style: String) = Json.parseToJsonElement(style).jsonObject

    private fun layerIds(style: String): List<String> =
        parse(style)["layers"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }

    private fun sourceUrls(style: String): List<String> =
        parse(style)["sources"]!!.jsonObject.values.mapNotNull { it.jsonObject["url"]?.jsonPrimitive?.content }

    @Test
    fun everyRegionFileIsAPmtilesFileSourceAndNoSourceNamesTheNetwork() {
        val style = LocalStyle.rewrite(regionTemplate, listOf(region, region2), glyphs)

        assertEquals(listOf(LocalStyle.pmtilesUrl(region), LocalStyle.pmtilesUrl(region2)), sourceUrls(style))
        assertTrue(sourceUrls(style).all { it.startsWith("pmtiles://file:///") && !it.contains('\\') })
        assertFalse(style.contains("http"), style)
        assertEquals(glyphs, parse(style)["glyphs"]!!.jsonPrimitive.content)
        assertFalse(parse(style).containsKey("sprite"))
    }

    @Test
    fun eachLayerOfTheVectorSourceIsCopiedForEveryFileAndOtherLayersStay() {
        val style = LocalStyle.rewrite(regionTemplate, listOf(region, region2), glyphs)

        assertEquals(
            listOf("background", "water-region0", "water-region1", "mark"),
            layerIds(style),
        )
        // The source with a network URL went, and so did its layer. The inline data stays.
        assertTrue(parse(style)["sources"]!!.jsonObject.containsKey("inline"))
        assertFalse(parse(style)["sources"]!!.jsonObject.containsKey("overlay"))
    }

    @Test
    fun withNoFileOnlyTheBackgroundAndLocalLayersStay() {
        val style = LocalStyle.rewrite(regionTemplate, emptyList(), glyphs)
        assertEquals(listOf("background", "mark"), layerIds(style))
        assertTrue(sourceUrls(style).isEmpty())
    }

    @Test
    fun aGlyphsOrSpriteUrlThatIsNotLocalIsRefused() {
        assertFailsWith<IllegalArgumentException> { LocalStyle.rewrite(regionTemplate, listOf(region), "https://example.invalid/{range}") }
        assertFailsWith<IllegalArgumentException> {
            LocalStyle.rewrite(regionTemplate, listOf(region), glyphs, sprite = "https://example.invalid/sprite")
        }
        assertFailsWith<IllegalArgumentException> { LocalStyle.rewrite("[]", listOf(region), glyphs) }
    }

    @Test
    fun aFontFaceWithANetworkUrlIsDropped() {
        val template = """
            {"version":8,"font-faces":{"A":"https://example.invalid/a.ttf","B":"asset://fonts/b.ttf"},
             "sources":{},"layers":[]}
        """.trimIndent()
        val faces = parse(LocalStyle.rewrite(template, emptyList(), glyphs))["font-faces"]!!.jsonObject
        assertEquals(setOf("B"), faces.keys)
    }

    @Test
    fun aWindowsPathBecomesAUrlThatStartsWithASlash() {
        val pmtiles = LocalStyle.pmtilesUrl(File("/x/y.pmtiles"))
        assertTrue(pmtiles.startsWith("pmtiles://file:///") && pmtiles.endsWith("/x/y.pmtiles"), pmtiles)
        assertFalse(pmtiles.contains('\\'))
        val mbtiles = LocalStyle.mbtilesUrl(File("/x/y.mbtiles"))
        assertTrue(mbtiles.startsWith("mbtiles:///") && mbtiles.endsWith("/x/y.mbtiles"), mbtiles)
    }

    @Test
    fun theCombinedStyleDrawsTheOldBoxFirstAndTheRegionFileOnTop() {
        val style = LocalStyle.rewriteCombined(regionTemplate, listOf(region), legacyTemplate, listOf(box), glyphs)

        // One background, then the box layers, then the region layers.
        assertEquals(listOf("background", "water-box0", "water-region0", "mark"), layerIds(style))
        assertEquals(setOf(LocalStyle.mbtilesUrl(box), LocalStyle.pmtilesUrl(region)), sourceUrls(style).toSet())
        assertFalse(style.contains("http"), style)
    }

    @Test
    fun withNoOldBoxTheCombinedStyleIsTheRegionStyle() {
        val combined = LocalStyle.rewriteCombined(regionTemplate, listOf(region), legacyTemplate, emptyList(), glyphs)
        assertEquals(LocalStyle.rewrite(regionTemplate, listOf(region), glyphs), combined)
    }

    @Test
    fun theRevisionsOfBothKindsOfFileMergeInTheCombinedStyle() {
        val style = LocalStyle.rewriteCombined(
            regionTemplate, listOf(region), legacyTemplate, listOf(box), glyphs,
            revisions = mapOf(box to 5L, region to 9L),
        )
        val revisions = parse(style)["metadata"]!!.jsonObject[LocalStyle.REVISION_KEY]!!.jsonObject
        assertEquals(setOf("openmaptiles-box0", "protomaps-region0"), revisions.keys)
        assertTrue(parse(style)["layers"] is JsonArray)
    }
}
