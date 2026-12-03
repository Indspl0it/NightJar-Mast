package dev.nightjar.mast.ui.design.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.lang.reflect.Modifier
import kotlin.math.abs

/**
 * Checks the dark colour tokens against the frozen design language. The kit text below is copied from
 * the v4 block of `kit.css` (the variable list and the scrim rule). Lines are wrapped at `;` only.
 *
 * @since apiLevel 1
 */
class ColorTokenTest {

    private val kit: Map<String, Color> = parseKit(KIT_CSS)

    @Test
    fun darkTokensEqualTheKit() {
        val c = njDarkColors
        val expected = mapOf(
            "--bg" to c.bg,
            "--s1" to c.surface1,
            "--s2" to c.surface2,
            "--s3" to c.surface3,
            "--s4" to c.surface4,
            "--t1" to c.text1,
            "--t2" to c.text2,
            "--t3" to c.text3,
            "--t4" to c.text4,
            "--acc" to c.primary,
            "--acc-ink" to c.onPrimary,
            "--acc-cont" to c.primaryContainer,
            "--ok" to c.verdictOk,
            "--sev-mid" to c.verdictWarn,
            "--sev-hi" to c.verdictBad,
            "--mark" to c.chartMark,
            "--n5" to c.net5G,
            "--n4" to c.net4G,
            "--n3" to c.net3G,
            "--n2" to c.net2G,
            "--nnone" to c.netNone,
            ".scrim background" to c.scrim,
        )
        expected.forEach { (kitName, token) ->
            val kitColor = kit[kitName]
            assertWithMessage("kit entry $kitName").that(kitColor).isNotNull()
            assertWithMessage("token for $kitName").that(token.toArgb()).isEqualTo(kitColor!!.toArgb())
        }
    }

    @Test
    fun darkTokensHaveTheSpecifiedHexValues() {
        val c = njDarkColors
        val expected = mapOf(
            "bg" to (c.bg to 0xFF111318),
            "surface1" to (c.surface1 to 0xFF191C21),
            "surface2" to (c.surface2 to 0xFF1E2228),
            "surface3" to (c.surface3 to 0xFF272B32),
            "surface4" to (c.surface4 to 0xFF31363E),
            "outline" to (c.outline to 0xFF59606B),
            "text1" to (c.text1 to 0xFFE2E6EE),
            "text2" to (c.text2 to 0xFFAEB4BF),
            "text3" to (c.text3 to 0xFF808794),
            "text4" to (c.text4 to 0xFF59606B),
            "primary" to (c.primary to 0xFFA6C8FF),
            "onPrimary" to (c.onPrimary to 0xFF0B2A50),
            "primaryContainer" to (c.primaryContainer to 0xFF23395A),
            "verdictOk" to (c.verdictOk to 0xFF7FD69B),
            "verdictWarn" to (c.verdictWarn to 0xFFF2C46B),
            "verdictBad" to (c.verdictBad to 0xFFFF8A72),
            "chartMark" to (c.chartMark to 0xFFFF8A72),
            "okContainer" to (c.okContainer to 0xFF293A35),
            "net5G" to (c.net5G to 0xFFB39DFF),
            "net4G" to (c.net4G to 0xFF6FA8FF),
            "net3G" to (c.net3G to 0xFF4FD1BE),
            "net2G" to (c.net2G to 0xFF8792A3),
            "netNone" to (c.netNone to 0xFF272B32),
            "navBg" to (c.navBg to 0xFF191C21),
            "navBorder" to (c.navBorder to 0xFF191C21),
            "controlOff" to (c.controlOff to 0xFF808794),
            "chartNeutral" to (c.chartNeutral to 0xFF808794),
            "badgeNewText" to (c.badgeNewText to 0xFF111318),
        )
        expected.forEach { (name, pair) ->
            assertWithMessage(name).that(pair.first.toArgb()).isEqualTo(pair.second.toInt())
        }
        assertThat(c.isDark).isTrue()
    }

    @Test
    fun textRanksStepDownFromOneToFour() {
        val c = njDarkColors
        assertThat(c.text1.luminance()).isGreaterThan(c.text2.luminance())
        assertThat(c.text2.luminance()).isGreaterThan(c.text3.luminance())
        assertThat(c.text3.luminance()).isGreaterThan(c.text4.luminance())
    }

    @Test
    fun surfacesStepUpFromTheBackgroundToSurfaceFour() {
        val c = njDarkColors
        val steps = listOf(c.bg, c.surface1, c.surface2, c.surface3, c.surface4).map { it.luminance() }
        assertThat(steps).isInStrictOrder()
    }

    @Test
    fun scrimIsBlackAtFiftyFivePercent() {
        val scrim = njDarkColors.scrim
        assertThat(scrim.copy(alpha = 1f).toArgb()).isEqualTo(0xFF000000.toInt())
        assertThat(scrim.alpha).isWithin(ALPHA_TOLERANCE).of(0.55f)
    }

    @Test
    fun lineIsTheMainTextColourAtTenPercent() {
        val line = njDarkColors.line
        assertThat(line.copy(alpha = 1f).toArgb()).isEqualTo(njDarkColors.text1.toArgb())
        assertThat(line.alpha).isWithin(ALPHA_TOLERANCE).of(0.10f)
    }

    @Test
    fun okContainerIsTheOkHueAtSixteenPercentOverTheCard() {
        val c = njDarkColors
        val tinted = tint(c.verdictOk, c.surface1, BADGE_TINT_ALPHA)
        assertThat(abs(c.okContainer.red - tinted.red)).isLessThan(CHANNEL_TOLERANCE)
        assertThat(abs(c.okContainer.green - tinted.green)).isLessThan(CHANNEL_TOLERANCE)
        assertThat(abs(c.okContainer.blue - tinted.blue)).isLessThan(CHANNEL_TOLERANCE)
    }

    @Test
    fun tintAlphasAreSixteenPercent() {
        assertThat(NET_CHIP_ALPHA).isEqualTo(0.16f)
        assertThat(BADGE_TINT_ALPHA).isEqualTo(0.16f)
    }

    @Test
    fun navigationBarIsTheCardTone() {
        val c = njDarkColors
        assertThat(c.navBg).isEqualTo(c.surface1)
        assertThat(c.navBorder).isEqualTo(c.navBg)
    }

    @Test
    fun noRedOrAmberContainerFillExists() {
        // The old kit had amber and red container fills. They are not tokens, so no screen can paint them.
        val banned = setOf(0xFF3A2C0E.toInt(), 0xFF3D1A22.toInt())
        publicColors(njDarkColors).forEach { (name, color) ->
            assertWithMessage("public NjColors.$name").that(color.toArgb()).isNotIn(banned)
        }
        publicColors(njDarkMapStyle).forEach { (name, color) ->
            assertWithMessage("public MapStyle.$name").that(color.toArgb()).isNotIn(banned)
        }
    }

    @Test
    fun severityHuesAndTheChartMarkAreNotPublic() {
        val c = njDarkColors
        val verdicts = setOf(c.verdictOk.toArgb(), c.verdictWarn.toArgb(), c.verdictBad.toArgb(), c.chartMark.toArgb())
        val publicNames = publicColors(c).map { it.first }
        assertThat(publicNames).containsNoneOf("verdictOk", "verdictWarn", "verdictBad", "chartMark")
        publicColors(c).forEach { (name, color) ->
            assertWithMessage("public NjColors.$name").that(color.toArgb()).isNotIn(verdicts)
        }
        publicColors(njDarkMapStyle).forEach { (name, color) ->
            assertWithMessage("public MapStyle.$name").that(color.toArgb()).isNotIn(verdicts)
        }
    }

    @Test
    fun theChartMarkIsTheAttackHue() {
        // One severity mark per screen: the header badge or one chart mark, in the same hue.
        assertThat(njDarkColors.chartMark).isEqualTo(njDarkColors.verdictBad)
    }

    @Test
    fun publicSurfaceIsExactlyTheSpecifiedTokens() {
        assertThat(publicColors(njDarkColors).map { it.first }).containsExactly(
            "bg", "surface1", "surface2", "surface3", "surface4", "line", "outline", "text1", "text2", "text3",
            "text4", "primary", "onPrimary", "primaryContainer", "okContainer", "net5G", "net4G", "net3G", "net2G",
            "netNone", "navBg", "navBorder", "controlOff", "chartNeutral", "badgeNewText", "scrim",
        )
    }

    @Test
    fun networkRampNeverReusesSeverityHues() {
        val c = njDarkColors
        val ramp = listOf(c.net5G, c.net4G, c.net3G, c.net2G).map { it.toArgb() }
        val severity = listOf(c.verdictOk, c.verdictWarn, c.verdictBad, c.chartMark).map { it.toArgb() }
        assertThat(ramp).containsNoneIn(severity)
        // 2G is slate: a low-saturation grey-blue, not a warm hue.
        val channels = listOf(c.net2G.red, c.net2G.green, c.net2G.blue)
        val saturation = (channels.max() - channels.min()) / channels.max()
        assertThat(saturation).isLessThan(SLATE_MAX_SATURATION)
        assertThat(c.net2G.blue).isGreaterThan(c.net2G.red)
    }

    @Test
    fun noServiceHasItsOwnToneOutsideTheRamp() {
        val c = njDarkColors
        assertThat(c.netNone).isEqualTo(c.surface3)
        assertThat(listOf(c.net5G, c.net4G, c.net3G, c.net2G)).doesNotContain(c.netNone)
    }

    @Test
    fun hatchIsTheFaintestText() {
        assertThat(njDarkColors.hatch).isEqualTo(njDarkColors.text4)
        assertThat(njLightColorsForTest().hatch).isEqualTo(njLightColorsForTest().text4)
    }

    @Test
    fun mapStyleIsBuiltFromTheSurfaces() {
        val m = njDarkMapStyle
        val c = njDarkColors
        assertThat(m.land).isEqualTo(c.surface1)
        assertThat(m.builtArea).isEqualTo(c.surface2)
        assertThat(m.park).isEqualTo(c.surface3)
        assertThat(m.minorRoad).isEqualTo(c.surface3)
        assertThat(m.majorRoad).isEqualTo(c.surface4)
        assertThat(m.water).isEqualTo(c.bg)
        assertThat(m.label).isEqualTo(c.text4)
        assertThat(m.labelStrong).isEqualTo(c.text3)
        assertThat(m.locationWedgeEdge).isEqualTo(c.primaryContainer)
    }

    @Test
    fun mapStyleHasTheSpecifiedValues() {
        val m = njDarkMapStyle
        val expected = mapOf(
            "land" to (m.land to 0xFF191C21),
            "park" to (m.park to 0xFF272B32),
            "water" to (m.water to 0xFF111318),
            "minorRoad" to (m.minorRoad to 0xFF272B32),
            "road" to (m.road to 0xFF2C3037),
            "majorRoad" to (m.majorRoad to 0xFF31363E),
            "highway" to (m.highway to 0xFF3A4049),
            "label" to (m.label to 0xFF59606B),
            "labelStrong" to (m.labelStrong to 0xFF808794),
            "waterLabel" to (m.waterLabel to 0xFF5D7596),
            "builtArea" to (m.builtArea to 0xFF1E2228),
            "locationWedgeEdge" to (m.locationWedgeEdge to 0xFF23395A),
            "locationWedgeFill" to (m.locationWedgeFill to 0xFF272D37),
        )
        expected.forEach { (name, pair) ->
            assertWithMessage(name).that(pair.first.toArgb()).isEqualTo(pair.second.toInt())
        }
    }

    @Test
    fun roadsStepLighterFromMinorToHighwayOnTheDarkMap() {
        val m = njDarkMapStyle
        val steps = listOf(m.minorRoad, m.road, m.majorRoad, m.highway).map { it.luminance() }
        assertThat(steps).isInStrictOrder()
    }

    @Test
    fun darkSchemeMapsTokensToMaterialRoles() {
        val c = njDarkColors
        val s = c.toColorScheme()
        val expected = listOf(
            "background" to (s.background to c.bg),
            "surface" to (s.surface to c.bg),
            "surfaceBright" to (s.surfaceBright to c.surface4),
            "surfaceContainerLow" to (s.surfaceContainerLow to c.surface1),
            "surfaceContainerHigh" to (s.surfaceContainerHigh to c.surface2),
            "surfaceContainerHighest" to (s.surfaceContainerHighest to c.surface3),
            "surfaceContainer" to (s.surfaceContainer to c.navBg),
            "outlineVariant" to (s.outlineVariant to c.line),
            "outline" to (s.outline to c.outline),
            "onSurface" to (s.onSurface to c.text1),
            "onBackground" to (s.onBackground to c.text1),
            "onSurfaceVariant" to (s.onSurfaceVariant to c.text2),
            "primary" to (s.primary to c.primary),
            "onPrimary" to (s.onPrimary to c.onPrimary),
            "primaryContainer" to (s.primaryContainer to c.primaryContainer),
            "onPrimaryContainer" to (s.onPrimaryContainer to c.primary),
            "secondaryContainer" to (s.secondaryContainer to c.primaryContainer),
            "onSecondaryContainer" to (s.onSecondaryContainer to c.primary),
            "scrim" to (s.scrim to c.scrim),
        )
        expected.forEach { (role, pair) ->
            assertWithMessage(role).that(pair.first.toArgb()).isEqualTo(pair.second.toArgb())
        }
    }

    @Test
    fun schemeHasNoSeverityHueInAnyRole() {
        val c = njDarkColors
        val severity = setOf(c.verdictOk.toArgb(), c.verdictWarn.toArgb(), c.verdictBad.toArgb(), c.chartMark.toArgb())
        val roles = schemeRoles(c.toColorScheme())
        roles.forEach { (role, color) ->
            assertWithMessage("scheme role $role").that(color.toArgb()).isNotIn(severity)
        }
    }

    @Test
    fun everySchemeRoleComesFromAPublicToken() {
        // Catches any role left at the M3 baseline purple or pink, including the fixed roles.
        val c = njDarkColors
        val tokens = publicColors(c).map { it.second.toArgb() }.toSet()
        val roles = schemeRoles(c.toColorScheme())
        roles.forEach { (role, color) ->
            assertWithMessage("scheme role $role").that(color.toArgb()).isIn(tokens)
        }
    }

    @Test
    fun schemeRoleListCoversEveryMaterialRole() {
        val names = schemeRoles(njDarkColors.toColorScheme()).map { it.first }
        assertThat(names.size).isAtLeast(MATERIAL_ROLE_COUNT)
        assertThat(names).containsAtLeast(
            "primaryFixed", "primaryFixedDim", "onPrimaryFixed", "onPrimaryFixedVariant",
            "secondaryFixed", "secondaryFixedDim", "onSecondaryFixed", "onSecondaryFixedVariant",
            "tertiaryFixed", "tertiaryFixedDim", "onTertiaryFixed", "onTertiaryFixedVariant",
            "error", "onError", "errorContainer", "onErrorContainer", "surfaceTint", "inversePrimary",
        )
    }

    @Test
    fun fixedRolesUseTheSpecifiedTokens() {
        val c = njDarkColors
        val s = c.toColorScheme()
        val expected = listOf(
            "primaryFixed" to (s.primaryFixed to c.primary),
            "primaryFixedDim" to (s.primaryFixedDim to c.primaryContainer),
            "onPrimaryFixed" to (s.onPrimaryFixed to c.onPrimary),
            "onPrimaryFixedVariant" to (s.onPrimaryFixedVariant to c.text1),
            "secondaryFixed" to (s.secondaryFixed to c.primary),
            "secondaryFixedDim" to (s.secondaryFixedDim to c.primaryContainer),
            "onSecondaryFixed" to (s.onSecondaryFixed to c.onPrimary),
            "onSecondaryFixedVariant" to (s.onSecondaryFixedVariant to c.text1),
            "tertiaryFixed" to (s.tertiaryFixed to c.text2),
            "tertiaryFixedDim" to (s.tertiaryFixedDim to c.surface3),
            "onTertiaryFixed" to (s.onTertiaryFixed to c.bg),
            "onTertiaryFixedVariant" to (s.onTertiaryFixedVariant to c.text1),
        )
        expected.forEach { (role, pair) ->
            assertWithMessage(role).that(pair.first.toArgb()).isEqualTo(pair.second.toArgb())
        }
    }

    private fun njLightColorsForTest(): NjColors = njColorsFor(dark = false)

    private companion object {
        const val ALPHA_TOLERANCE = 0.003f
        const val CHANNEL_TOLERANCE = 0.01f
        const val SLATE_MAX_SATURATION = 0.25f

        /** Colour roles in the Material 3 1.5 colour scheme: 36 base roles plus 12 fixed roles. */
        const val MATERIAL_ROLE_COUNT = 48

        /** [fg] at [alpha] over [bg], as an opaque colour. */
        fun tint(fg: Color, bg: Color, alpha: Float): Color = Color(
            red = fg.red * alpha + bg.red * (1f - alpha),
            green = fg.green * alpha + bg.green * (1f - alpha),
            blue = fg.blue * alpha + bg.blue * (1f - alpha),
        )

        /**
         * Lists every colour role of a [ColorScheme] through its public JVM getters, so a role added by
         * a newer Material 3 version is checked without editing this test.
         */
        fun schemeRoles(scheme: ColorScheme): List<Pair<String, Color>> = publicColors(scheme)

        /**
         * Lists the public colour properties of a token holder through their JVM getters. Compose
         * colours are inline classes, so their getters return `long`. Internal members carry a `$`
         * module suffix in their JVM name and are skipped.
         */
        fun publicColors(holder: Any): List<Pair<String, Color>> = holder.javaClass.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) }
            .filter { it.parameterCount == 0 && it.returnType == java.lang.Long.TYPE }
            .filter { it.name.startsWith("get") && !it.name.contains('$') }
            .sortedBy { declarationOrder(holder, it.name) }
            .map { method ->
                val name = method.name.removePrefix("get").substringBefore('-')
                    .replaceFirstChar { it.lowercaseChar() }
                name to Color((method.invoke(holder) as Long).toULong())
            }

        private fun declarationOrder(holder: Any, getter: String): Int {
            val field = getter.removePrefix("get").substringBefore('-').replaceFirstChar { it.lowercaseChar() }
            return holder.javaClass.declaredFields.indexOfFirst { it.name == field }
        }

        private val HEX = Regex("#([0-9A-Fa-f]{6})")
        private val RGBA = Regex("""rgba\((\d+),(\d+),(\d+),([.\d]+)\)""")

        /** Reads the kit excerpt into named colours: `--var` entries and `selector property` literals. */
        fun parseKit(css: String): Map<String, Color> {
            val out = mutableMapOf<String, Color>()
            val text = css.lines().joinToString("") { it.trim() }
            Regex("""(--[a-z0-9-]+):#([0-9A-Fa-f]{6})""").findAll(text).forEach {
                out[it.groupValues[1]] = hex(it.groupValues[2])
            }
            Regex("""([.\w -]+)\{([^}]*)\}""").findAll(text).forEach { rule ->
                val selector = rule.groupValues[1].trim()
                rule.groupValues[2].split(';').forEach { decl ->
                    val property = decl.substringBefore(':').trim()
                    val value = decl.substringAfter(':', "")
                    HEX.find(value)?.let { out["$selector $property"] = hex(it.groupValues[1]) }
                    RGBA.find(value)?.let {
                        val (r, g, b, a) = it.destructured
                        out["$selector $property"] = Color(r.toInt(), g.toInt(), b.toInt(), (a.toFloat() * MAX).toInt())
                    }
                }
            }
            return out
        }

        private const val MAX = 255
        private fun hex(digits: String): Color = Color(0xFF000000 or digits.toLong(16))

        /** Excerpt of `kit.css` (the v4 block), wrapped at `;`. */
        val KIT_CSS = """
            .v4{--bg:#111318;--s1:#191C21;--s2:#1E2228;--s3:#272B32;--s4:#31363E;
            --t1:#E2E6EE;--t2:#AEB4BF;--t3:#808794;--t4:#59606B;
            --acc:#A6C8FF;--acc-ink:#0B2A50;--acc-cont:#23395A;
            --sev-hi:#FF8A72;--sev-mid:#F2C46B;--ok:#7FD69B;--mark:#FF8A72;
            --n5:#B39DFF;--n4:#6FA8FF;--n3:#4FD1BE;--n2:#8792A3;--nnone:#272B32;}
            .scrim{position:absolute;inset:0;background:rgba(0,0,0,.55);z-index:20}
        """
    }
}
