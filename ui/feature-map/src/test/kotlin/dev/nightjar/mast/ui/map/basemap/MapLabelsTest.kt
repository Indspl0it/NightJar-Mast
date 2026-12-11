package dev.nightjar.mast.ui.map.basemap

import java.util.Locale
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

class MapLabelsTest {

    private fun between(key: String, from: String, to: String) =
        """["all", [">=", ["to-string", ["get", "$key"]], "$from"], ["<", ["to-string", ["get", "$key"]], "$to"]]"""

    private fun noGlyphs(key: String) =
        """["any", ${between(key, "\\u0700", "\\u0800")}, ${between(key, "\\u1400", "\\u1680")}, """ +
            """${between(key, "\\u1800", "\\u18b0")}]"""

    private fun branch(key: String) =
        """["all", ["has", "$key"], ["is-supported-script", ["to-string", ["get", "$key"]]], ["!", ${noGlyphs(key)}]], """ +
            """["get", "$key"]"""

    private val latinFallback = """["coalesce", ["get", "name:latin"], ["get", "name:en"], """ +
        """["case", ["all", ["has", "name"], ["!", ${noGlyphs("name")}]], ["get", "name"], ""]]"""

    @Test
    fun aLanguageTriesItsNameThenTheLocalNameOnlyWhenTheEngineCanDrawThem() {
        assertEquals(
            """["case", ${branch("name:hi")}, ${branch("name")}, $latinFallback]""",
            MapLabels.expression(Locale.forLanguageTag("hi-IN")),
        )
    }

    @Test
    fun aScriptOfTheLanguageGivesItsOwnBranchFirst() {
        assertEquals(
            """["case", ${branch("name:zh-Hant")}, ${branch("name:zh")}, ${branch("name")}, $latinFallback]""",
            MapLabels.expression(Locale.forLanguageTag("zh-Hant-TW")),
        )
    }

    @Test
    fun aScriptOfTheLanguageIsTriedFirst() {
        assertEquals(listOf("name:zh-Hant", "name:zh"), MapLabels.nameKeys(Locale.forLanguageTag("zh-Hant-TW")))
        assertEquals(listOf("name:sr-Latn", "name:sr"), MapLabels.nameKeys(Locale.forLanguageTag("sr-Latn-RS")))
    }

    @Test
    fun oldAndroidLanguageCodesUseTheCurrentCode() {
        assertEquals(listOf("name:he"), MapLabels.nameKeys(Locale.forLanguageTag("iw-IL")))
        assertEquals(listOf("name:id"), MapLabels.nameKeys(Locale.forLanguageTag("in-ID")))
    }

    @Test
    fun aRightToLeftLanguageUsesTheSameRule() {
        assertEquals(
            """["case", ${branch("name:ar")}, ${branch("name")}, $latinFallback]""",
            MapLabels.expression(Locale.forLanguageTag("ar-AE")),
        )
    }

    @Test
    fun aLocaleWithoutALanguageStillChecksTheLocalName() {
        assertEquals(
            """["case", ${branch("name")}, $latinFallback]""",
            MapLabels.expression(Locale.ROOT),
        )
    }

    @Test
    fun everyLocalBranchChecksTheScriptBeforeItShowsTheName() {
        val expression = MapLabels.expression(Locale.forLanguageTag("ta-IN"))

        assertEquals(2, Regex("is-supported-script").findAll(expression).count())
        assertTrue(expression.indexOf("name:ta") < expression.indexOf("\"name:latin\""))
    }

    @Test
    fun theStyleTokensAreReplacedByTheExpressionAndTheFontStack() {
        val style = """{"layout": {"text-field": "@label_text", "text-font": "@label_font"}}"""

        val out = MapLabels.localized(style, Locale.forLanguageTag("ta-IN"))

        assertFalse("@label_text" in out)
        assertFalse("@label_font" in out)
        assertTrue("\"name:ta\"" in out)
        assertTrue("[\"Noto Sans Regular\"]" in out)
    }

    @Test
    fun theFontStackStartsWithLatinAndHasNoDuplicates() {
        assertEquals("Noto Sans Regular", MapLabels.FONT_STACK.first())
        assertEquals(MapLabels.FONT_STACK.size, MapLabels.FONT_STACK.toSet().size)
    }
}
