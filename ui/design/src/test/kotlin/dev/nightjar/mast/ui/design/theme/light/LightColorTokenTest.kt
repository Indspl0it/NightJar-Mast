package dev.nightjar.mast.ui.design.theme.light

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.ui.design.theme.njColorsFor
import dev.nightjar.mast.ui.design.theme.njDarkColors
import dev.nightjar.mast.ui.design.theme.toColorScheme
import org.junit.Test

/** Checks the light tokens against the specified values and the rules shared with the dark tokens. */
class LightColorTokenTest {

    @Test
    fun lightTokensHaveTheSpecifiedHexValues() {
        val c = njLightColors
        val expected = mapOf(
            "bg" to (c.bg to 0xFFF9F9FF),
            "surface1" to (c.surface1 to 0xFFF3F3F9),
            "surface2" to (c.surface2 to 0xFFECEDF4),
            "surface3" to (c.surface3 to 0xFFE2E4EC),
            "surface4" to (c.surface4 to 0xFFD8DBE4),
            "outline" to (c.outline to 0xFF757A86),
            "text1" to (c.text1 to 0xFF191C21),
            "text2" to (c.text2 to 0xFF44474E),
            "text3" to (c.text3 to 0xFF585D69),
            "text4" to (c.text4 to 0xFF757A86),
            "primary" to (c.primary to 0xFF415F91),
            "onPrimary" to (c.onPrimary to 0xFFFFFFFF),
            "primaryContainer" to (c.primaryContainer to 0xFFD6E3FF),
            "verdictOk" to (c.verdictOk to 0xFF2F7A2B),
            "verdictWarn" to (c.verdictWarn to 0xFF7C5400),
            "verdictBad" to (c.verdictBad to 0xFFB53A22),
            "chartMark" to (c.chartMark to 0xFFB53A22),
            "okContainer" to (c.okContainer to 0xFFD4E0D8),
            "net5G" to (c.net5G to 0xFF6A4FD6),
            "net4G" to (c.net4G to 0xFF2B6ED4),
            "net3G" to (c.net3G to 0xFF00796B),
            "net2G" to (c.net2G to 0xFF5E6A7D),
            "netNone" to (c.netNone to 0xFFE2E4EC),
            "navBg" to (c.navBg to 0xFFF3F3F9),
            "navBorder" to (c.navBorder to 0xFFF3F3F9),
            "controlOff" to (c.controlOff to 0xFF757A86),
            "chartNeutral" to (c.chartNeutral to 0xFF757A86),
            "badgeNewText" to (c.badgeNewText to 0xFFFFFFFF),
        )
        expected.forEach { (name, pair) ->
            assertWithMessage(name).that(pair.first.toArgb()).isEqualTo(pair.second.toInt())
        }
        assertThat(c.isDark).isFalse()
    }

    @Test
    fun faintTextReachesFourPointFiveToOneOnEverySurfaceThatCarriesIt() {
        // The 11-29 lesson: text3 must reach 4.5:1 on surface3 (tags, flagged tiles) and surface4, not only on bg.
        val c = njLightColors
        listOf(c.bg, c.surface1, c.surface2, c.surface3, c.surface4).forEach { surface ->
            assertWithMessage("text3 on ${surface.toArgb().toUInt().toString(16)}")
                .that(contrast(c.text3, surface)).isAtLeast(BODY)
        }
        assertThat(c.text3.luminance()).isGreaterThan(c.text2.luminance())
        assertThat(c.text4.luminance()).isGreaterThan(c.text3.luminance())
    }

    @Test
    fun mainAndSecondaryTextReachBodyContrastOnEverySurface() {
        val c = njLightColors
        listOf(c.bg, c.surface1, c.surface2, c.surface3, c.surface4).forEach { surface ->
            assertThat(contrast(c.text1, surface)).isAtLeast(BODY)
            assertThat(contrast(c.text2, surface)).isAtLeast(BODY)
        }
        assertThat(contrast(c.primary, c.primaryContainer)).isAtLeast(BODY)
        assertThat(contrast(c.onPrimary, c.primary)).isAtLeast(BODY)
    }

    @Test
    fun severityGlyphsReachBodyContrastOnTheCard() {
        val c = njLightColors
        listOf(c.verdictOk, c.verdictWarn, c.verdictBad).forEach { hue ->
            assertThat(contrast(hue, c.surface1)).isAtLeast(BODY)
        }
        assertThat(c.chartMark).isEqualTo(c.verdictBad)
    }

    @Test
    fun surfacesStepDarkerFromTheBackgroundToSurfaceFour() {
        val c = njLightColors
        val steps = listOf(c.bg, c.surface1, c.surface2, c.surface3, c.surface4).map { it.luminance() }
        assertThat(steps).isInStrictOrder(compareByDescending<Float> { it })
    }

    @Test
    fun scrimIsBlackAtFortyPercent() {
        val scrim = njLightColors.scrim
        assertThat(scrim.copy(alpha = 1f).toArgb()).isEqualTo(0xFF000000.toInt())
        assertThat(scrim.alpha).isWithin(ALPHA_TOLERANCE).of(0.40f)
    }

    @Test
    fun newBadgeTextIsWhiteOnTheSlateNetworkColour() {
        assertThat(njLightColors.badgeNewText.toArgb()).isEqualTo(Color.White.toArgb())
        assertThat(njLightColors.net2G.toArgb()).isEqualTo(0xFF5E6A7D.toInt())
        assertThat(contrast(njLightColors.badgeNewText, njLightColors.net2G)).isAtLeast(BODY)
    }

    @Test
    fun themeSelectsEachPaletteByBrightness() {
        assertThat(njColorsFor(dark = true)).isSameInstanceAs(njDarkColors)
        assertThat(njColorsFor(dark = false)).isSameInstanceAs(njLightColors)
    }

    @Test
    fun lightSchemeMapsTokensToMaterialRoles() {
        val c = njLightColors
        val s = c.toColorScheme()
        assertThat(s.background).isEqualTo(c.bg)
        assertThat(s.surface).isEqualTo(c.bg)
        assertThat(s.surfaceContainerLow).isEqualTo(c.surface1)
        assertThat(s.surfaceContainerHigh).isEqualTo(c.surface2)
        assertThat(s.surfaceContainerHighest).isEqualTo(c.surface3)
        assertThat(s.surfaceContainer).isEqualTo(c.navBg)
        assertThat(s.outline).isEqualTo(c.outline)
        assertThat(s.outlineVariant).isEqualTo(c.line)
        assertThat(s.onSurface).isEqualTo(c.text1)
        assertThat(s.onSurfaceVariant).isEqualTo(c.text2)
        assertThat(s.primary).isEqualTo(c.primary)
        assertThat(s.onPrimary).isEqualTo(c.onPrimary)
        assertThat(s.primaryContainer).isEqualTo(c.primaryContainer)
        assertThat(s.scrim).isEqualTo(c.scrim)
        // Light uses the bright and dim roles the other way round from dark.
        assertThat(s.surfaceBright).isEqualTo(c.bg)
        assertThat(s.surfaceDim).isEqualTo(c.surface3)
        // Error roles stay neutral: no red from the Material baseline.
        assertThat(s.error).isEqualTo(c.text1)
        assertThat(s.errorContainer).isEqualTo(c.surface3)
    }

    @Test
    fun lightMapStyleIsNeutralAndLabelsAreReadable() {
        val m = njLightMapStyle
        val c = njLightColors
        val severity = listOf(c.verdictOk, c.verdictWarn, c.verdictBad, c.chartMark).map { it.toArgb() }
        mapColors().forEach { (name, color) ->
            assertWithMessage("map $name").that(color.toArgb()).isNotIn(severity)
        }
        assertThat(contrast(m.label, m.land)).isAtLeast(BODY)
        assertThat(contrast(m.labelStrong, m.land)).isAtLeast(BODY)
        assertThat(contrast(m.label, m.water)).isAtLeast(BODY)
        assertThat(contrast(m.waterLabel, m.water)).isAtLeast(BODY)
        // Roads step darker from minor to highway, so the hierarchy reads on a light land.
        val steps = listOf(m.minorRoad, m.road, m.majorRoad, m.highway).map { it.luminance() }
        assertThat(steps).isInStrictOrder(compareByDescending<Float> { it })
        assertThat(m.land.luminance()).isGreaterThan(m.highway.luminance())
    }

    @Test
    fun lightMapStyleHasTheSpecifiedValues() {
        val m = njLightMapStyle
        val expected = mapOf(
            "land" to (m.land to 0xFFF3F3F9),
            "park" to (m.park to 0xFFE2E4EC),
            "water" to (m.water to 0xFFD9E3F0),
            "minorRoad" to (m.minorRoad to 0xFFFFFFFF),
            "road" to (m.road to 0xFFE9EAF1),
            "majorRoad" to (m.majorRoad to 0xFFD8DBE4),
            "highway" to (m.highway to 0xFFC4C9D6),
            "label" to (m.label to 0xFF585D69),
            "labelStrong" to (m.labelStrong to 0xFF3A3F4A),
            "waterLabel" to (m.waterLabel to 0xFF38588F),
            "builtArea" to (m.builtArea to 0xFFECEDF4),
            "locationWedgeEdge" to (m.locationWedgeEdge to 0xFF9DB8EE),
            "locationWedgeFill" to (m.locationWedgeFill to 0xFFD6E3FF),
        )
        expected.forEach { (name, pair) ->
            assertWithMessage(name).that(pair.first.toArgb()).isEqualTo(pair.second.toInt())
        }
    }

    private fun mapColors(): List<Pair<String, Color>> {
        val m = njLightMapStyle
        return listOf(
            "land" to m.land, "park" to m.park, "water" to m.water, "minorRoad" to m.minorRoad,
            "road" to m.road, "majorRoad" to m.majorRoad, "highway" to m.highway, "label" to m.label,
            "labelStrong" to m.labelStrong, "waterLabel" to m.waterLabel, "builtArea" to m.builtArea,
            "locationWedgeEdge" to m.locationWedgeEdge, "locationWedgeFill" to m.locationWedgeFill,
        )
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (maxOf(la, lb) + OFFSET) / (minOf(la, lb) + OFFSET)
    }

    private companion object {
        const val BODY = 4.5
        const val OFFSET = 0.05
        const val ALPHA_TOLERANCE = 0.005f
    }
}
