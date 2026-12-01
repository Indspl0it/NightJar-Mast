package dev.nightjar.mast.store.export.pdf

import dev.nightjar.mast.store.export.html.SummaryCss
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The colours of the generated summary style sheet and of the PDF palette equal the `:ui:design`
 * tokens, and none is red or amber. The tokens are read from their source files, apart from the
 * build task that writes the style sheet, so a wrong mapping in the task shows here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SummaryColoursFromTokensTest {

    private lateinit var css: String

    @Before
    fun setUp() {
        css = SummaryCss.load(RuntimeEnvironment.getApplication().assets)
    }

    private fun block(text: String, open: String): Map<String, Int> {
        val start = text.indexOf(open)
        assertTrue(start >= 0, "style sheet has no $open")
        val body = text.substring(start + open.length, text.indexOf('}', start))
        return Regex("--([a-z0-9-]+)\\s*:\\s*#([0-9A-Fa-f]{6})\\s*;").findAll(body)
            .associate { it.groupValues[1] to it.groupValues[2].toInt(16) }
    }

    private fun lightBlock() = block(css, ":root {")
    private fun darkBlock() = block(css.substring(css.indexOf("prefers-color-scheme: dark")), ":root {")

    /** The expected CSS token values of a palette, by the mapping of the build task. */
    private fun expected(tokens: Map<String, DesignTokenFiles.Token>): Map<String, Int> {
        fun rgb(name: String) = tokens.getValue(name).rgb
        val line = tokens.getValue("line")
        val bg = rgb("bg")
        fun blend(shift: Int): Int {
            val f = (line.rgb shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return Math.round(f * line.alpha + b * (1f - line.alpha))
        }
        return mapOf(
            "bg" to bg,
            "surface1" to rgb("surface1"),
            "surface2" to rgb("surface2"),
            "line" to ((blend(16) shl 16) or (blend(8) shl 8) or blend(0)),
            "text1" to rgb("text1"),
            "text2" to rgb("text2"),
            "text3" to rgb("text3"),
            "primary" to rgb("primary"),
            "net5g" to rgb("net5G"),
            "net4g" to rgb("net4G"),
            "net3g" to rgb("net3G"),
            "net2g" to rgb("net2G"),
            "chart-neutral" to rgb("chartNeutral"),
            "verdict-ok" to rgb("verdictOk"),
            "verdict-warn" to rgb("text2"),
            "verdict-bad" to rgb("text1"),
        )
    }

    @Test
    fun theLightBlockEqualsTheLightTokens() {
        assertEquals(expected(DesignTokenFiles.lightTokens()), lightBlock())
    }

    @Test
    fun theDarkBlockEqualsTheDarkTokens() {
        assertEquals(expected(DesignTokenFiles.darkTokens()), darkBlock())
    }

    @Test
    fun thePdfPaletteEqualsTheLightTokens() {
        val palette = PdfPalette.fromCss(css)
        val light = expected(DesignTokenFiles.lightTokens())
        val opaque = 0xFF shl 24
        for (ink in PdfInk.entries) {
            assertEquals(opaque or light.getValue(ink.token), palette.argb(ink), "PDF colour of $ink")
        }
    }

    @Test
    fun noGeneratedColourIsRedOrAmber() {
        for ((name, rgb) in lightBlock() + darkBlock()) {
            assertFalse(isRedOrAmber(rgb), "--$name is red or amber")
        }
    }

    @Test
    fun theStyleSheetRulesHoldNoHandWrittenColour() {
        // Everything after the two token blocks is layout. It may name colours only as var(--token).
        val rules = css.substring(css.indexOf("* { box-sizing"))
        assertFalse(Regex("#[0-9A-Fa-f]{3,8}\\b").containsMatchIn(rules), "a hex colour in the rules")
        assertFalse(Regex("\\b(rgb|rgba|hsl|hsla)\\(").containsMatchIn(rules), "a colour function in the rules")
        assertNotNull(Regex("var\\(--text1\\)").find(rules))
    }

    @Test
    fun theSourceOfTheStyleSheetHoldsNoHexColour() {
        val base = File("src/main/export-css/summary.base.css")
        assertTrue(base.isFile, "base style sheet not found: ${base.absolutePath}")
        assertFalse(Regex("#[0-9A-Fa-f]{3,8}\\b").containsMatchIn(base.readText()))
        assertFalse(File("src/main/assets/export/summary.css").exists(), "a hand-written summary.css came back")
    }

    private fun isRedOrAmber(rgb: Int): Boolean {
        val r = ((rgb shr 16) and 0xFF) / 255f
        val g = ((rgb shr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val delta = max - minOf(r, g, b)
        if (max == 0f || delta / max < 0.25f) return false
        val hue = when (max) {
            r -> 60f * (((g - b) / delta + 6f) % 6f)
            g -> 60f * ((b - r) / delta + 2f)
            else -> 60f * ((r - g) / delta + 4f)
        }
        return hue < 65f || hue > 340f
    }
}
