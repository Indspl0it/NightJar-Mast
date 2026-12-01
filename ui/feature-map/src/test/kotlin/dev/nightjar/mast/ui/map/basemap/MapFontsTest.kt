package dev.nightjar.mast.ui.map.basemap

import org.junit.Test
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MapFontsTest {

    private val gated = LabelScripts.GATED
    private val all = LabelScripts.ALL.map { it.code }.toSet()

    private fun candidate(
        path: String,
        scripts: Set<String>,
        weight: Int = 400,
        italic: Boolean = false,
        ttc: Int = 0,
    ) = FontCandidate(path, ttc, italic, weight, scripts)

    @Test
    fun noScriptIsWrittenRightToLeft() {
        val codes = LabelScripts.ALL.map { it.code }
        for (rtl in listOf("Arab", "Hebr", "Syrc", "Thaa", "Nkoo")) assertFalse(rtl in codes, rtl)
        val rtlRanges = listOf(0x0590..0x08FF, 0xFB1D..0xFDFF, 0xFE70..0xFEFF)
        for (script in LabelScripts.ALL) {
            for (range in script.ranges) {
                assertTrue(rtlRanges.none { it.first <= range.last && range.first <= it.last }, "${script.code} $range")
            }
        }
    }

    @Test
    fun theRangesAreWrittenAsUnicodeRanges() {
        assertEquals(listOf("U+0B80-0BFF"), LabelScripts.byCode("Taml")?.rangeTexts())
        assertEquals(
            listOf("U+0900-097F", "U+A8E0-A8FF", "U+1CD0-1CFF"),
            LabelScripts.byCode("Deva")?.rangeTexts(),
        )
    }

    @Test
    fun eachScriptTakesTheFileWithTheWeightNearestTo400() {
        val set = FontFaces.build(
            listOf(
                candidate("/f/TamilBold.ttf", setOf("Taml"), weight = 700),
                candidate("/f/TamilRegular.ttf", setOf("Taml"), weight = 400),
                candidate("/f/TamilLight.ttf", setOf("Taml"), weight = 300),
            ),
        )

        assertEquals(listOf("file:///f/TamilRegular.ttf"), set.faces.map { it.url })
        assertEquals(setOf("Taml"), set.scripts)
    }

    @Test
    fun oneFileForSeveralScriptsIsOneFaceWithAllRanges() {
        val set = FontFaces.build(listOf(candidate("/f/Multi.otf", setOf("Beng", "Guru"))))

        assertEquals(1, set.faces.size)
        assertEquals(listOf("U+0980-09FF", "U+0A00-0A7F"), set.faces.single().ranges)
    }

    @Test
    fun collectionsItalicFilesOtherFormatsAndFilesWithNoScriptAreSkipped() {
        val set = FontFaces.build(
            listOf(
                candidate("/f/A.ttc", setOf("Deva")),
                candidate("/f/B.ttf", setOf("Deva"), ttc = 1),
                candidate("/f/C.ttf", setOf("Deva"), italic = true),
                candidate("/f/D.woff2", setOf("Deva")),
                candidate("/f/E.ttf", emptySet()),
                candidate("", setOf("Deva")),
            ),
        )

        assertEquals(FontFaceSet.NONE, set)
    }

    @Test
    fun theResultIsTheSameForTheSameInputInAnyOrder() {
        val a = candidate("/f/A.ttf", setOf("Deva", "Taml"))
        val b = candidate("/f/B.ttf", setOf("Beng"))
        val c = candidate("/f/C.ttf", setOf("Beng"))

        assertEquals(FontFaces.build(listOf(a, b, c)), FontFaces.build(listOf(c, b, a)))
        assertEquals("file:///f/B.ttf", FontFaces.build(listOf(c, b)).faces.single().url)
    }

    @Test
    fun theGateGoesOnlyWhenEveryRejectedScriptHasAFace() {
        val missingOne = FontFaces.build(listOf(candidate("/f/A.ttf", gated - "Khmr")))
        val complete = FontFaces.build(listOf(candidate("/f/A.ttf", gated)))

        assertFalse(missingOne.coversGatedScripts)
        assertTrue(complete.coversGatedScripts)
    }

    @Test
    fun theStyleGetsValidFontFacesForTheFontOfTheLabels() {
        val faces = FontFaces.build(listOf(candidate("/system/fonts/NotoSansDevanagari-VF.ttf", setOf("Deva"))))

        val json = MapLabels.fontFacesJson(faces)

        assertEquals(
            "\"font-faces\": {\"Noto Sans Regular\": [{\"url\": \"file:///system/fonts/NotoSansDevanagari-VF.ttf\", " +
                "\"unicode-range\": [\"U+0900-097F\", \"U+A8E0-A8FF\", \"U+1CD0-1CFF\"]}]}",
            json,
        )
        assertEquals("", MapLabels.fontFacesJson(FontFaceSet.NONE))
    }

    @Test
    fun aPathWithAQuoteOrBackslashIsEscaped() {
        val faces = FontFaces.build(listOf(candidate("/f/a\"b\\c.ttf", setOf("Deva"))))

        assertTrue(MapLabels.fontFacesJson(faces).contains("\"url\": \"file:///f/a\\\"b/c.ttf\""))
    }

    @Test
    fun noFacesLeavesTheLabelRuleAsItWas() {
        val style = "{\"layers\": [{\"layout\": {\"text-field\": \"@label_text\", \"text-font\": \"@label_font\"}}]}"

        val out = MapLabels.localized(style, Locale.forLanguageTag("hi"))

        assertFalse(out.contains("font-faces"))
        assertTrue(out.contains("is-supported-script"))
    }

    @Test
    fun facesForEveryRejectedScriptDropTheGateAndAddTheFaces() {
        val faces = FontFaces.build(listOf(candidate("/f/All.ttf", all)))
        val style = "{\"version\": 8, \"layers\": [{\"layout\": {\"text-field\": \"@label_text\", \"text-font\": \"@label_font\"}}]}"

        val out = MapLabels.localized(style, Locale.forLanguageTag("ta"), faces)

        assertFalse(out.contains("is-supported-script"))
        assertTrue(out.contains("[\"has\", \"name:ta\"]"))
        assertTrue(out.startsWith("{\"font-faces\": {\"Noto Sans Regular\": ["))
        assertTrue(out.contains("\"text-font\": [\"Noto Sans Regular\"]"))
    }

    @Test
    fun faceForOnlySomeRejectedScriptsKeepTheGateButStillAddTheFaces() {
        val faces = FontFaces.build(listOf(candidate("/f/Some.ttf", setOf("Deva", "Taml"))))
        val style = "{\"layers\": [{\"layout\": {\"text-field\": \"@label_text\"}}]}"

        val out = MapLabels.localized(style, Locale.forLanguageTag("hi"), faces)

        assertTrue(out.contains("is-supported-script"))
        assertTrue(out.contains("font-faces"))
    }

    @Test
    fun aStyleThatHasItsOwnFontFacesKeepsThem() {
        val faces = FontFaces.build(listOf(candidate("/f/All.ttf", all)))
        val style = "{\"font-faces\": {\"X\": []}, \"layers\": []}"

        assertEquals(1, Regex("font-faces").findAll(MapLabels.localized(style, Locale.ENGLISH, faces)).count())
    }

    @Test
    fun noScriptWithAFontFaceIsInTheNoGlyphRanges() {
        for (script in LabelScripts.ALL) {
            for (range in script.ranges) {
                assertTrue(
                    MapLabels.NO_GLYPH_RANGES.none { it.first <= range.last && range.first <= it.last },
                    "${script.code} $range is in a no-glyph range",
                )
            }
        }
    }

    @Test
    fun aThaanaNameNeverReachesALabelWithOrWithoutFaces() {
        for (shaped in listOf(false, true)) {
            val expression = MapLabels.expression(Locale.forLanguageTag("dv"), shapedScripts = shaped)
            // The name:dv branch, the name branch and the local name at the end each carry the range test.
            assertEquals(3, Regex("\"\\\\u0700\"").findAll(expression).count(), "shaped=$shaped")
        }
    }

    @Test
    fun theSameInputGivesTheSameStyle() {
        val faces = FontFaces.build(listOf(candidate("/f/All.ttf", all)))
        val style = "{\"layers\": [{\"layout\": {\"text-field\": \"@label_text\"}}]}"

        assertEquals(
            MapLabels.localized(style, Locale.forLanguageTag("zh-Hant"), faces),
            MapLabels.localized(style, Locale.forLanguageTag("zh-Hant"), faces),
        )
    }
}
