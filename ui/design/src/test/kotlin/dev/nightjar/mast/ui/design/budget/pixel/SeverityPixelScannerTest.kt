package dev.nightjar.mast.ui.design.budget.pixel

import androidx.compose.ui.graphics.toArgb
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.ui.design.theme.light.njLightColors
import dev.nightjar.mast.ui.design.theme.njDarkColors
import org.junit.Assert.assertThrows
import org.junit.Test
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/**
 * The golden pixel scanner on plain images: the colour match, the mark grouping, the regions, a
 * seeded image with red text, and synthetic screens in the shape of the frozen design language.
 */
class SeverityPixelScannerTest {

    // The palette.

    @Test
    fun `the palette matches the severity tokens of both themes`() {
        assertThat(SeverityPalette.Dark.bad).isEqualTo(njDarkColors.verdictBad.toArgb())
        assertThat(SeverityPalette.Dark.warn).isEqualTo(njDarkColors.verdictWarn.toArgb())
        assertThat(SeverityPalette.Light.bad).isEqualTo(njLightColors.verdictBad.toArgb())
        assertThat(SeverityPalette.Light.warn).isEqualTo(njLightColors.verdictWarn.toArgb())
        assertThat(SeverityPalette.forTheme(dark = true)).isEqualTo(SeverityPalette.Dark)
        assertThat(SeverityPalette.forTheme(dark = false)).isEqualTo(SeverityPalette.Light)
    }

    @Test
    fun `the two hues of one theme are far apart, so a pixel cannot match both by accident`() {
        for (palette in listOf(SeverityPalette.Dark, SeverityPalette.Light)) {
            assertThat(SeverityPixelScanner.deltaE(palette.bad, palette.warn))
                .isGreaterThan(2 * SeverityPixelScanner.DEFAULT_MAX_DELTA_E)
        }
    }

    // The colour match.

    @Test
    fun `an exact severity pixel matches and a neutral pixel does not`() {
        val image = image(3, 1, DARK_BAD, DARK_WARN, BG)
        val scan = scan(image)
        assertThat(scan.hueAt(0, 0)).isEqualTo(SeverityHue.BAD)
        assertThat(scan.hueAt(1, 0)).isEqualTo(SeverityHue.WARN)
        assertThat(scan.hueAt(2, 0)).isNull()
        assertThat(scan.severityPixels).isEqualTo(2)
    }

    @Test
    fun `a pixel near the hue matches and a pixel just outside the limit does not`() {
        val near = 0xFFFC8A72.toInt()
        val far = 0xFFE07058.toInt()
        assertThat(SeverityPixelScanner.deltaE(near, DARK_BAD)).isAtMost(SeverityPixelScanner.DEFAULT_MAX_DELTA_E)
        assertThat(SeverityPixelScanner.deltaE(far, DARK_BAD)).isGreaterThan(SeverityPixelScanner.DEFAULT_MAX_DELTA_E)
        val scan = scan(image(2, 1, near, far))
        assertThat(scan.hueAt(0, 0)).isEqualTo(SeverityHue.BAD)
        assertThat(scan.hueAt(1, 0)).isNull()
    }

    @Test
    fun `the dark hues do not match on a light scan, and the light hues do not match on a dark scan`() {
        val darkScan = SeverityPixelScanner.scan(image(2, 1, LIGHT_BAD, LIGHT_WARN), SeverityPalette.Dark, 0)
        val lightScan = SeverityPixelScanner.scan(image(2, 1, DARK_BAD, DARK_WARN), SeverityPalette.Light, 0)
        assertThat(darkScan.severityPixels).isEqualTo(0)
        assertThat(lightScan.severityPixels).isEqualTo(0)
    }

    @Test
    fun `a pixel that is not opaque is blended over black first`() {
        val halfBad = (0x80 shl 24) or (DARK_BAD and 0xFFFFFF)
        val clear = DARK_BAD and 0xFFFFFF
        val scan = scan(image(2, 1, halfBad, clear))
        assertThat(scan.severityPixels).isEqualTo(0)
    }

    @Test
    fun `a limit of 0 matches only the exact hue, and a bad limit is refused`() {
        val scan = SeverityPixelScanner.scan(image(2, 1, DARK_BAD, 0xFFFC8A72.toInt()), SeverityPalette.Dark, 0, 0.0)
        assertThat(scan.severityPixels).isEqualTo(1)
        assertThrows(IllegalArgumentException::class.java) {
            SeverityPixelScanner.scan(image(1, 1, BG), SeverityPalette.Dark, 0, Double.NaN)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SeverityPixelScanner.scan(image(1, 1, BG), SeverityPalette.Dark, 0, -1.0)
        }
    }

    // The image.

    @Test
    fun `an image with the wrong pixel count or a negative size is refused`() {
        assertThrows(IllegalArgumentException::class.java) { PixelImage(2, 2, IntArray(3)) }
        assertThrows(IllegalArgumentException::class.java) { PixelImage(-1, 0, IntArray(0)) }
    }

    @Test
    fun `an empty image has no severity pixel and no mark`() {
        val scan = scan(PixelImage(0, 0, IntArray(0)))
        assertThat(scan.severityPixels).isEqualTo(0)
        assertThat(scan.markCount).isEqualTo(0)
        assertThat(scan.hueAt(0, 0)).isNull()
    }

    // The marks.

    @Test
    fun `pixels that touch on a corner form one mark`() {
        val canvas = Canvas(10, 10)
        canvas.fill(PixelRect(1, 1, 3, 3), DARK_BAD)
        canvas.fill(PixelRect(3, 3, 5, 5), DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0)
        assertThat(scan.markCount).isEqualTo(1)
        assertThat(scan.marks.single().bounds).isEqualTo(PixelRect(1, 1, 5, 5))
        assertThat(scan.marks.single().pixels).isEqualTo(8)
    }

    @Test
    fun `parts within the merge distance join, and parts farther apart stay two marks`() {
        val canvas = Canvas(60, 10)
        canvas.fill(PixelRect(0, 0, 4, 4), DARK_BAD)
        canvas.fill(PixelRect(8, 0, 12, 4), DARK_BAD) // A gap of 4 pixels.
        canvas.fill(PixelRect(40, 0, 44, 4), DARK_BAD) // A gap of 28 pixels.
        val joined = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 6)
        assertThat(joined.markCount).isEqualTo(2)
        assertThat(joined.marks.first().bounds).isEqualTo(PixelRect(0, 0, 12, 4))
        val apart = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 3)
        assertThat(apart.markCount).isEqualTo(3)
        val negative = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, -5)
        assertThat(negative.markCount).isEqualTo(3)
    }

    @Test
    fun `joins are transitive through a part in the middle`() {
        val canvas = Canvas(40, 4)
        canvas.fill(PixelRect(0, 0, 2, 2), DARK_BAD)
        canvas.fill(PixelRect(7, 0, 9, 2), DARK_BAD)
        canvas.fill(PixelRect(14, 0, 16, 2), DARK_BAD)
        assertThat(SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 5).markCount).isEqualTo(1)
    }

    @Test
    fun `the hue of a mark is the hue of most of its pixels, and a tie counts as bad`() {
        val canvas = Canvas(10, 2)
        canvas.fill(PixelRect(0, 0, 3, 1), DARK_WARN)
        canvas.fill(PixelRect(3, 0, 4, 1), DARK_BAD)
        assertThat(SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0).marks.single().hue)
            .isEqualTo(SeverityHue.WARN)
        val tie = Canvas(4, 1)
        tie.fill(PixelRect(0, 0, 1, 1), DARK_WARN)
        tie.fill(PixelRect(1, 0, 2, 1), DARK_BAD)
        assertThat(SeverityPixelScanner.scan(tie.image(), SeverityPalette.Dark, 0).marks.single().hue)
            .isEqualTo(SeverityHue.BAD)
    }

    @Test
    fun `marks are listed from top to bottom, then from left to right`() {
        val canvas = Canvas(30, 30)
        canvas.fill(PixelRect(20, 20, 22, 22), DARK_BAD)
        canvas.fill(PixelRect(20, 0, 22, 2), DARK_BAD)
        canvas.fill(PixelRect(0, 0, 2, 2), DARK_WARN)
        val tops = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0).marks.map { it.bounds.left to it.bounds.top }
        assertThat(tops).containsExactly(0 to 0, 20 to 0, 20 to 20).inOrder()
    }

    @Test
    fun `more marks than the list limit are counted, not lost`() {
        val side = 70
        val canvas = Canvas(side * 2, side * 2)
        for (y in 0 until side) for (x in 0 until side) canvas.fill(PixelRect(x * 2, y * 2, x * 2 + 1, y * 2 + 1), DARK_BAD)
        // 4 900 single pixels, 1 pixel apart: none touch, and the merge distance is 0.
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0)
        assertThat(scan.marks).hasSize(SeverityPixelScanner.MAX_MARKS)
        assertThat(scan.markCount).isAtLeast(side * side)
        assertThat(scan.violations(SeverityRegions(emptyList(), emptyList()), maxMarks = 2)).isNotEmpty()
    }

    // The regions and the rules.

    @Test
    fun `pixels inside a rectangle are counted after the clip and the exempt areas`() {
        val canvas = Canvas(10, 10)
        canvas.fill(PixelRect(0, 0, 10, 10), DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0)
        assertThat(scan.pixelsInside(PixelRect(-5, -5, 2, 2))).isEqualTo(4)
        assertThat(scan.pixelsInside(PixelRect(8, 8, 50, 50))).isEqualTo(4)
        assertThat(scan.pixelsInside(PixelRect(5, 5, 5, 9))).isEqualTo(0)
        assertThat(scan.pixelsInside(PixelRect(0, 0, 4, 4), listOf(PixelRect(0, 0, 2, 4)))).isEqualTo(8)
    }

    @Test
    fun `a severity pixel in a text node or a button breaks the budget`() {
        val canvas = Canvas(40, 20)
        canvas.fill(PixelRect(2, 2, 6, 6), DARK_BAD)
        canvas.fill(PixelRect(30, 2, 34, 6), DARK_WARN)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 6)
        val regions = SeverityRegions(
            guarded = listOf(
                GuardedRegion(PixelRect(0, 0, 10, 10), GuardedRegion.Kind.TEXT, "Threat"),
                GuardedRegion(PixelRect(28, 0, 40, 10), GuardedRegion.Kind.BUTTON, "Block 2G"),
                GuardedRegion(PixelRect(12, 0, 26, 10), GuardedRegion.Kind.TEXT, "Clean"),
            ),
            exempt = emptyList(),
        )
        val problems = scan.violations(regions, maxMarks = 2)
        assertThat(problems).hasSize(2)
        assertThat(problems[0]).contains("text \"Threat\"")
        assertThat(problems[1]).contains("a button \"Block 2G\"")
    }

    @Test
    fun `a glyph inside a button is exempt`() {
        val canvas = Canvas(40, 20)
        canvas.fill(PixelRect(2, 2, 6, 6), DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 6)
        val regions = SeverityRegions(
            guarded = listOf(GuardedRegion(PixelRect(0, 0, 40, 20), GuardedRegion.Kind.BUTTON, "Row")),
            exempt = listOf(PixelRect(0, 0, 8, 8)),
        )
        assertThat(scan.violations(regions, maxMarks = 1)).isEmpty()
    }

    @Test
    fun `more marks than recorded break the budget, and a negative record counts as 0`() {
        val canvas = Canvas(40, 4)
        canvas.fill(PixelRect(0, 0, 2, 2), DARK_BAD)
        canvas.fill(PixelRect(30, 0, 32, 2), DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 6)
        val none = SeverityRegions(emptyList(), emptyList())
        assertThat(scan.violations(none, maxMarks = 2)).isEmpty()
        assertThat(scan.violations(none, maxMarks = 1).single()).contains("2 marks")
        assertThat(scan.violations(none, maxMarks = -3).single()).contains("at most 0")
    }

    @Test
    fun `the report names at most ten regions and counts the rest`() {
        val canvas = Canvas(10, 10)
        canvas.fill(PixelRect(0, 0, 10, 10), DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0)
        val guarded = (0 until 12).map { GuardedRegion(PixelRect(0, 0, 10, 10), GuardedRegion.Kind.TEXT, "t$it") }
        val problems = scan.violations(SeverityRegions(guarded, emptyList()), maxMarks = 1)
        assertThat(problems).hasSize(11)
        assertThat(problems.last()).isEqualTo("and 2 more regions with severity pixels")
    }

    // The seeded images. They are drawn in code, so they follow the severity tokens.

    @Test
    fun `a seeded screen with red text breaks the budget`() {
        val canvas = Canvas(160, 60)
        canvas.drawText(SEEDED_TEXT_BOX, DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, MERGE_PX)
        val problems = scan.violations(SEEDED_TEXT, maxMarks = 1)
        assertWithMessage("The red text must be found").that(problems).isNotEmpty()
        assertThat(problems.first()).contains("text \"Threat\"")
    }

    @Test
    fun `the same text in a neutral colour keeps the budget`() {
        val canvas = Canvas(160, 60)
        canvas.drawText(SEEDED_TEXT_BOX, NEUTRAL_TEXT)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, MERGE_PX)
        assertThat(scan.severityPixels).isEqualTo(0)
        assertThat(scan.violations(SEEDED_TEXT, maxMarks = 0)).isEmpty()
    }

    // Synthetic screens in the shape of the frozen design language: one header badge and the marks of one chart.

    @Test
    fun `a screen with a header badge and one chart of incident marks keeps its recorded marks`() {
        val none = SeverityRegions(emptyList(), emptyList())
        for (incidents in 0..6) {
            val canvas = syntheticScreen(incidents)
            val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, MERGE_PX)
            val recorded = 1 + incidents
            assertWithMessage("$incidents incidents: ${scan.violations(none, recorded)}")
                .that(scan.violations(none, recorded)).isEmpty()
            assertThat(scan.markCount).isEqualTo(recorded)
        }
    }

    @Test
    fun `a screen with one more mark than recorded breaks the budget`() {
        val none = SeverityRegions(emptyList(), emptyList())
        val scan = SeverityPixelScanner.scan(syntheticScreen(3).image(), SeverityPalette.Dark, MERGE_PX)
        assertThat(scan.violations(none, maxMarks = 3).single()).contains("4 marks")
    }

    @Test
    fun `the header badge is the first mark of a synthetic screen`() {
        val scan = SeverityPixelScanner.scan(syntheticScreen(2).image(), SeverityPalette.Dark, MERGE_PX)
        val hero = scan.marks.first()
        assertThat(hero.hue).isEqualTo(SeverityHue.BAD)
        assertThat(hero.bounds.right - hero.bounds.left).isAtLeast(40)
    }

    @Test
    fun `a ring incident mark is one mark and its hole is not a severity pixel`() {
        val canvas = Canvas(40, 40)
        canvas.fillRing(20, 20, outer = 8, inner = 5, argb = DARK_BAD)
        val scan = SeverityPixelScanner.scan(canvas.image(), SeverityPalette.Dark, 0)
        assertThat(scan.markCount).isEqualTo(1)
        assertThat(scan.hueAt(20, 20)).isNull()
    }

    /** A 400 by 120 screen: a header badge on the left, and [incidents] dots in a row on one chart. */
    private fun syntheticScreen(incidents: Int): Canvas {
        val canvas = Canvas(400, 120)
        canvas.fillCircle(30, 30, 24, DARK_BAD)
        for (i in 0 until incidents) canvas.fillCircle(80 + i * 40, 90, 6, DARK_BAD)
        return canvas
    }

    private fun scan(image: PixelImage): SeverityScan = SeverityPixelScanner.scan(image, SeverityPalette.Dark, 0)

    private fun image(width: Int, height: Int, vararg argb: Int): PixelImage = PixelImage(width, height, argb)

    private fun resource(path: String): PixelImage {
        val loader = checkNotNull(javaClass.classLoader) { "No class loader" }
        val stream = checkNotNull(loader.getResourceAsStream(path)) { "No test resource $path" }
        val buffered: BufferedImage = stream.use { checkNotNull(ImageIO.read(it)) { "Not an image: $path" } }
        val pixels = IntArray(buffered.width * buffered.height)
        buffered.getRGB(0, 0, buffered.width, buffered.height, pixels, 0, buffered.width)
        return PixelImage(buffered.width, buffered.height, pixels)
    }

    /** A plain image with the dark background, for drawing test marks. */
    private class Canvas(val width: Int, val height: Int) {
        private val pixels = IntArray(width * height) { BG }

        fun fill(rect: PixelRect, argb: Int) {
            val area = rect.clip(width, height)
            for (y in area.top until area.bottom) for (x in area.left until area.right) pixels[y * width + x] = argb
        }

        fun image(): PixelImage = PixelImage(width, height, pixels.copyOf())

        fun fillCircle(cx: Int, cy: Int, radius: Int, argb: Int) = fillRing(cx, cy, radius, 0, argb)

        /** Fills the pixels whose distance from the centre is above [inner] and at most [outer]. */
        fun fillRing(cx: Int, cy: Int, outer: Int, inner: Int, argb: Int) {
            for (y in (cy - outer)..(cy + outer)) for (x in (cx - outer)..(cx + outer)) {
                if (x !in 0 until width || y !in 0 until height) continue
                val d2 = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                if (d2 <= outer * outer && (inner == 0 || d2 > inner * inner)) pixels[y * width + x] = argb
            }
        }

        /** Stands in for a line of text: thin vertical strokes with gaps, so it has glyph-like pixels, not a solid block. */
        fun drawText(box: PixelRect, argb: Int) {
            var x = box.left
            while (x < box.right) {
                fill(PixelRect(x, box.top, x + 2, box.bottom), argb)
                x += 4
            }
        }
    }

    private companion object {
        val DARK_BAD = 0xFFFF8A72.toInt()
        val DARK_WARN = 0xFFF2C46B.toInt()
        val LIGHT_BAD = 0xFFB53A22.toInt()
        val LIGHT_WARN = 0xFF7C5400.toInt()
        val BG = 0xFF111318.toInt()

        /** 6 px merge distance at 1 pixel per dp. */
        const val MERGE_PX = 6

        val NEUTRAL_TEXT = 0xFFAEB4BF.toInt()

        /** The text of the seeded screens: "Threat" drawn at 12, 17 to 126, 36. */
        val SEEDED_TEXT_BOX = PixelRect(12, 17, 126, 36)
        val SEEDED_TEXT = SeverityRegions(
            guarded = listOf(GuardedRegion(SEEDED_TEXT_BOX, GuardedRegion.Kind.TEXT, "Threat")),
            exempt = emptyList(),
        )
    }
}
