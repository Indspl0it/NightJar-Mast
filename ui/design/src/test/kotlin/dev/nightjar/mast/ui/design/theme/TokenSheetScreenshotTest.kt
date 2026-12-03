package dev.nightjar.mast.ui.design.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The theme entry provides every token set and fills the M3 theme. The token sheet golden shows every
 * colour, type style and shape of the theme in the shared matrix (dark and light).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class TokenSheetScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private val composeRule get() = screenshots.compose

    @Test
    fun themeProvidesTokensThroughCompositionLocals() {
        var colors: NjColors? = null
        var type: NjType? = null
        var shapes: NjShapes? = null
        var spacing: NjSpacing? = null
        var sizes: NjSizes? = null
        composeRule.setContent {
            NjMastTheme {
                colors = NjMastTheme.colors
                type = NjMastTheme.type
                shapes = NjMastTheme.shapes
                spacing = NjMastTheme.spacing
                sizes = NjMastTheme.sizes
            }
        }
        composeRule.waitForIdle()
        assertThat(colors).isSameInstanceAs(njDarkColors)
        assertThat(type).isSameInstanceAs(njType)
        assertThat(shapes).isSameInstanceAs(njShapes)
        assertThat(spacing).isSameInstanceAs(njSpacing)
        assertThat(sizes).isSameInstanceAs(njSizes)
    }

    @Test
    fun themeFillsTheM3ColourSchemeTypographyAndShapes() {
        var scheme: ColorScheme? = null
        var typography: Typography? = null
        var m3Shapes: Shapes? = null
        composeRule.setContent {
            NjMastTheme {
                scheme = MaterialTheme.colorScheme
                typography = MaterialTheme.typography
                m3Shapes = MaterialTheme.shapes
            }
        }
        composeRule.waitForIdle()
        assertThat(scheme?.background).isEqualTo(njDarkColors.bg)
        assertThat(scheme?.surfaceContainerLow).isEqualTo(njDarkColors.surface1)
        assertThat(scheme?.primary).isEqualTo(njDarkColors.primary)
        assertThat(scheme?.onSurface).isEqualTo(njDarkColors.text1)
        assertThat(typography?.bodyLarge).isEqualTo(njType.body)
        assertThat(typography?.headlineMedium).isEqualTo(njType.headline)
        assertThat(m3Shapes?.small).isEqualTo(njShapes.listTile)
        assertThat(m3Shapes?.extraLarge).isEqualTo(njShapes.largeContainer)
    }

    @Test
    fun darkIsTheDefaultTheme() {
        var isDark: Boolean? = null
        composeRule.setContent {
            NjMastTheme { isDark = NjMastTheme.colors.isDark }
        }
        composeRule.waitForIdle()
        assertThat(isDark).isTrue()
    }

    @Test
    fun tokenSheet() = screenshots.njScreenshot("token_sheet", height = null) { TokenSheet() }
}

/** Every colour, type style and shape of the current theme, on one sheet. Test content only. */
@Composable
private fun TokenSheet() {
    val c = NjMastTheme.colors
    val t = NjMastTheme.type
    val s = NjMastTheme.shapes
    val sp = NjMastTheme.spacing
    Column(
        modifier = Modifier.background(c.bg).padding(sp.screenSide),
        verticalArrangement = Arrangement.spacedBy(sp.screenGap),
    ) {
        Text("Colours", style = t.section, color = c.text1)
        val swatches = listOf(
            "bg" to c.bg, "surface1" to c.surface1, "surface2" to c.surface2, "surface3" to c.surface3,
            "surface4" to c.surface4, "line" to c.line, "outline" to c.outline, "text1" to c.text1,
            "text2" to c.text2, "text3" to c.text3, "text4" to c.text4, "primary" to c.primary,
            "onPrimary" to c.onPrimary, "primaryContainer" to c.primaryContainer, "okContainer" to c.okContainer,
            "verdictOk" to c.verdictOk, "verdictWarn" to c.verdictWarn, "verdictBad" to c.verdictBad,
            "chartMark" to c.chartMark,
            "net5G" to c.net5G, "net4G" to c.net4G, "net3G" to c.net3G, "net2G" to c.net2G, "netNone" to c.netNone,
            "navBg" to c.navBg, "navBorder" to c.navBorder, "controlOff" to c.controlOff,
            "chartNeutral" to c.chartNeutral, "badgeNewText" to c.badgeNewText, "scrim" to c.scrim,
        )
        swatches.chunked(SWATCHES_PER_ROW).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(sp.s)) {
                row.forEach { (name, colour) -> Swatch(name, colour, c.outline, t.chartAxis, c.text2) }
            }
        }

        Text("Type", style = t.section, color = c.text1)
        listOf(
            "headline" to t.headline, "topTitle" to t.topTitle, "heroTitle" to t.heroTitle, "brand" to t.brand,
            "sectionAside" to t.sectionAside, "simValue" to t.simValue,
            "cardTitle" to t.cardTitle, "rowTitle" to t.rowTitle, "button" to t.button, "body" to t.body,
            "sub" to t.sub, "section" to t.section, "rowSub" to t.rowSub, "chip" to t.chip,
            "chipSelected" to t.chipSelected, "eyebrow" to t.eyebrow, "tag" to t.tag,
            "navLabel" to t.navLabel, "navLabelActive" to t.navLabelActive, "netType" to t.netType,
            "chartAxis" to t.chartAxis, "mono" to t.mono, "bigNumber" to t.bigNumber,
        ).forEach { (name, style) -> Text("$name 0123456789", style = style, color = c.text1) }

        Text("Shapes", style = t.section, color = c.text1)
        val shapeSamples: List<Pair<String, Shape>> = listOf(
            "largeContainer" to s.largeContainer, "sheet" to s.sheet, "card" to s.card,
            "groupedFirst" to s.groupedFirst, "groupedMiddle" to s.groupedMiddle,
            "groupedLast" to s.groupedLast, "tile" to s.tile, "listTile" to s.listTile,
            "mapPreview" to s.mapPreview, "codeBox" to s.codeBox, "field" to s.field, "tag" to s.tag,
            "chip" to s.chip, "netTypeChip" to s.netTypeChip, "segmentFirst" to s.segmentFirst,
            "segmentMiddle" to s.segmentMiddle, "segmentLast" to s.segmentLast,
            "meterSegment" to s.meterSegment, "pill" to s.pill,
        )
        shapeSamples.chunked(SWATCHES_PER_ROW).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(sp.s)) {
                row.forEach { (name, shape) ->
                    Column(modifier = Modifier.width(SAMPLE_WIDTH.dp)) {
                        Box(Modifier.size(SAMPLE_WIDTH.dp, SHAPE_HEIGHT.dp).background(c.surface3, shape))
                        Text(name, style = t.chartAxis, color = c.text2)
                    }
                }
            }
        }
    }
}

@Composable
private fun Swatch(name: String, colour: Color, border: Color, labelStyle: TextStyle, labelColour: Color) {
    Column(modifier = Modifier.width(SAMPLE_WIDTH.dp)) {
        Box(Modifier.size(SAMPLE_WIDTH.dp, SWATCH_HEIGHT.dp).background(colour).border(1.dp, border))
        Text(name, style = labelStyle, color = labelColour)
    }
}

private const val SWATCHES_PER_ROW = 4
private const val SAMPLE_WIDTH = 84
private const val SWATCH_HEIGHT = 32
private const val SHAPE_HEIGHT = 56
