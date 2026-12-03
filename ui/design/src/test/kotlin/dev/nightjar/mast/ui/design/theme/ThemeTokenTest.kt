package dev.nightjar.mast.ui.design.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontListFontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.ResourceFont
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.ui.design.R
import org.junit.Test

/** Font, type, spacing, shape and size tokens equal the frozen design language, and the M3 mappings use them. */
class ThemeTokenTest {

    // Fonts.

    @Test
    fun uiFamilyIsTheSystemSansSerifFace() {
        assertThat(NjFonts.ui).isEqualTo(FontFamily.SansSerif)
    }

    @Test
    fun monoFamilyBundlesRobotoMonoInTheTwoWeights() {
        assertFamily(
            family = NjFonts.mono,
            resId = R.font.roboto_mono_variable,
            weights = listOf(FontWeight.Normal, FontWeight.Medium),
        )
    }

    /** The family holds one bundled resource font per weight, and each sets the variable weight axis. */
    private fun assertFamily(family: FontFamily, resId: Int, weights: List<FontWeight>) {
        assertThat(family).isInstanceOf(FontListFontFamily::class.java)
        val fonts = (family as FontListFontFamily).fonts.map { it as ResourceFont }
        assertThat(fonts.map { it.weight }).containsExactlyElementsIn(weights).inOrder()
        fonts.forEach { font ->
            assertThat(font.resId).isEqualTo(resId)
            assertThat(font.variationSettings)
                .isEqualTo(FontVariation.Settings(FontVariation.weight(font.weight.weight)))
        }
    }

    // Type.

    private data class Expected(
        val name: String,
        val style: TextStyle,
        val size: Int,
        val lineHeight: Int,
        val weight: FontWeight,
        val letterSpacing: TextUnit = 0.em,
        val family: FontFamily = NjFonts.ui,
    )

    private val expectedStyles: List<Expected> = with(njType) {
        listOf(
            Expected("headline", headline, 28, 34, FontWeight.Normal),
            Expected("topTitle", topTitle, 22, 28, FontWeight.Normal),
            Expected("heroTitle", heroTitle, 22, 28, FontWeight.Medium),
            Expected("brand", brand, 22, 28, FontWeight.Normal),
            Expected("cardTitle", cardTitle, 15, 20, FontWeight.Medium),
            Expected("rowTitle", rowTitle, 15, 20, FontWeight.Medium),
            Expected("button", button, 14, 20, FontWeight.Medium),
            Expected("body", body, 14, 20, FontWeight.Normal),
            Expected("sub", sub, 13, 18, FontWeight.Normal),
            Expected("section", section, 14, 20, FontWeight.Medium),
            Expected("sectionAside", sectionAside, 13, 18, FontWeight.Normal),
            Expected("rowSub", rowSub, 13, 18, FontWeight.Normal),
            Expected("chip", chip, 14, 20, FontWeight.Medium),
            Expected("chipSelected", chipSelected, 14, 20, FontWeight.Medium),
            Expected("eyebrow", eyebrow, 14, 20, FontWeight.Medium),
            Expected("tag", tag, 13, 18, FontWeight.Medium),
            Expected("navLabel", navLabel, 13, 16, FontWeight.Medium),
            Expected("navLabelActive", navLabelActive, 13, 16, FontWeight.Medium),
            Expected("netType", netType, 13, 16, FontWeight.Medium),
            Expected("chartAxis", chartAxis, 11, 14, FontWeight.Normal),
            Expected("mono", mono, 13, 18, FontWeight.Normal, 0.em, NjFonts.mono),
            Expected("bigNumber", bigNumber, 34, 38, FontWeight.Normal),
            Expected("simValue", simValue, 28, 32, FontWeight.Normal),
        )
    }

    @Test
    fun typeStylesEqualTheDesignLanguage() {
        expectedStyles.forEach { e ->
            assertWithMessage("${e.name} size").that(e.style.fontSize).isEqualTo(e.size.sp)
            assertWithMessage("${e.name} line height").that(e.style.lineHeight).isEqualTo(e.lineHeight.sp)
            assertWithMessage("${e.name} weight").that(e.style.fontWeight).isEqualTo(e.weight)
            assertWithMessage("${e.name} letter spacing").that(e.style.letterSpacing).isEqualTo(e.letterSpacing)
            assertWithMessage("${e.name} family").that(e.style.fontFamily).isEqualTo(e.family)
        }
    }

    @Test
    fun everyTypeStyleUsesTabularNumerals() {
        expectedStyles.forEach { e ->
            assertWithMessage("${e.name} numerals").that(e.style.fontFeatureSettings).isEqualTo("tnum")
        }
    }

    @Test
    fun onlyWeights400And500AreUsed() {
        expectedStyles.forEach { e ->
            assertWithMessage("${e.name} weight").that(e.style.fontWeight)
                .isAnyOf(FontWeight.Normal, FontWeight.Medium)
        }
    }

    @Test
    fun noLabelIsSmallerThanThirteenExceptChartAxis() {
        expectedStyles.filter { it.name != "chartAxis" }.forEach { e ->
            assertWithMessage("${e.name} size").that(e.style.fontSize.value).isAtLeast(13f)
        }
    }

    @Test
    fun noStyleSpacesLettersApart() {
        expectedStyles.forEach { e ->
            assertWithMessage("${e.name} letter spacing").that(e.style.letterSpacing).isEqualTo(0.em)
        }
    }

    @Test
    fun uiTextAndMonospaceUseDifferentFamilies() {
        assertThat(NjFonts.ui).isNotEqualTo(NjFonts.mono)
    }

    @Test
    fun m3TypographyUsesTheKitStyles() {
        val typography = njType.toTypography()
        assertThat(typography.headlineMedium).isEqualTo(njType.headline)
        assertThat(typography.titleLarge).isEqualTo(njType.topTitle)
        assertThat(typography.titleMedium).isEqualTo(njType.cardTitle)
        assertThat(typography.titleSmall).isEqualTo(njType.rowTitle)
        assertThat(typography.labelLarge).isEqualTo(njType.button)
        assertThat(typography.bodyLarge).isEqualTo(njType.body)
        assertThat(typography.bodyMedium).isEqualTo(njType.sub)
        assertThat(typography.bodySmall).isEqualTo(njType.rowSub)
        assertThat(typography.labelMedium).isEqualTo(njType.chip)
        assertThat(typography.labelSmall).isEqualTo(njType.tag)
        assertThat(typography.displaySmall).isEqualTo(njType.bigNumber)
    }

    @Test
    fun m3RolesTheKitDoesNotNameStillUseTheKitFamilyAndTabularNumerals() {
        val typography = njType.toTypography()
        listOf(
            typography.displayLarge,
            typography.displayMedium,
            typography.headlineLarge,
            typography.headlineSmall,
        ).forEach { style ->
            assertThat(style.fontFamily).isEqualTo(NjFonts.ui)
            assertThat(style.fontFeatureSettings).isEqualTo("tnum")
        }
    }

    @Test
    fun emphasizedRolesAreTheBaseRoleAtWeight500() {
        val t = njType.toTypography()
        val pairs = listOf(
            t.displayLarge to t.displayLargeEmphasized,
            t.displayMedium to t.displayMediumEmphasized,
            t.displaySmall to t.displaySmallEmphasized,
            t.headlineLarge to t.headlineLargeEmphasized,
            t.headlineMedium to t.headlineMediumEmphasized,
            t.headlineSmall to t.headlineSmallEmphasized,
            t.titleLarge to t.titleLargeEmphasized,
            t.titleMedium to t.titleMediumEmphasized,
            t.titleSmall to t.titleSmallEmphasized,
            t.bodyLarge to t.bodyLargeEmphasized,
            t.bodyMedium to t.bodyMediumEmphasized,
            t.bodySmall to t.bodySmallEmphasized,
            t.labelLarge to t.labelLargeEmphasized,
            t.labelMedium to t.labelMediumEmphasized,
            t.labelSmall to t.labelSmallEmphasized,
        )
        pairs.forEach { (base, emphasized) ->
            assertThat(emphasized).isEqualTo(base.copy(fontWeight = FontWeight.Medium))
        }
    }

    @Test
    fun emphasizedChipRoleEqualsTheSelectedChipStyle() {
        val t = njType.toTypography()
        assertThat(t.labelMediumEmphasized).isEqualTo(njType.chipSelected)
    }

    // Spacing.

    @Test
    fun spacingEqualsTheDesignLanguage() {
        with(njSpacing) {
            assertThat(listOf(xs, s, m, l, xl)).containsExactly(4.dp, 8.dp, 12.dp, 16.dp, 24.dp).inOrder()
            assertThat(screenGap).isEqualTo(20.dp)
            assertThat(rowGap).isEqualTo(14.dp)
            assertThat(screenSide).isEqualTo(16.dp)
            assertThat(groupedListGap).isEqualTo(2.dp)
            assertThat(segmentGap).isEqualTo(2.dp)
            assertThat(checkGap).isEqualTo(6.dp)
        }
    }

    // Shapes.

    /** Corner radii in dp, in the order top start, top end, bottom end, bottom start. */
    private fun RoundedCornerShape.radii(): List<Float> {
        // At density 1, one pixel is one dp. A large box keeps the percent-based pill unclamped.
        val box = Size(SHAPE_BOX, SHAPE_BOX)
        val density = Density(1f)
        return listOf(topStart, topEnd, bottomEnd, bottomStart).map { it.toPx(box, density) }
    }

    private fun all(radius: Float): List<Float> = listOf(radius, radius, radius, radius)

    @Test
    fun shapesEqualTheDesignLanguage() {
        with(njShapes) {
            assertThat(largeContainer.radii()).isEqualTo(all(28f))
            assertThat(sheet.radii()).isEqualTo(listOf(28f, 28f, 0f, 0f))
            assertThat(card.radii()).isEqualTo(all(26f))
            assertThat(tile.radii()).isEqualTo(all(22f))
            assertThat(listTile.radii()).isEqualTo(all(16f))
            assertThat(calendarCell.radii()).isEqualTo(all(16f))
            assertThat(mapPreview.radii()).isEqualTo(all(22f))
            assertThat(codeBox.radii()).isEqualTo(all(18f))
            assertThat(field.radii()).isEqualTo(all(14f))
            assertThat(meterSegment.radii()).isEqualTo(all(3f))
            assertThat(pill.radii()).isEqualTo(all(SHAPE_BOX / 2))
        }
    }

    @Test
    fun tagsChipsAndNetworkChipsAreFullyRound() {
        with(njShapes) {
            assertThat(tag.radii()).isEqualTo(all(SHAPE_BOX / 2))
            assertThat(chip.radii()).isEqualTo(all(SHAPE_BOX / 2))
            assertThat(netTypeChip.radii()).isEqualTo(all(SHAPE_BOX / 2))
        }
    }

    @Test
    fun groupedListHasOuterAndInnerCorners() {
        with(njShapes) {
            assertThat(groupedSingle.radii()).isEqualTo(all(26f))
            assertThat(groupedFirst.radii()).isEqualTo(listOf(26f, 26f, 6f, 6f))
            assertThat(groupedMiddle.radii()).isEqualTo(all(6f))
            assertThat(groupedLast.radii()).isEqualTo(listOf(6f, 6f, 26f, 26f))
        }
    }

    @Test
    fun connectedButtonGroupSegmentsHaveRoundedOuterEndsAndSmallInnerCorners() {
        with(njShapes) {
            assertThat(segmentSingle.radii()).isEqualTo(all(20f))
            assertThat(segmentFirst.radii()).isEqualTo(listOf(20f, 8f, 8f, 20f))
            assertThat(segmentMiddle.radii()).isEqualTo(all(8f))
            assertThat(segmentLast.radii()).isEqualTo(listOf(8f, 20f, 20f, 8f))
        }
    }

    @Test
    fun m3ShapesClimbTheKitRadiiAndNoRoleIsAPill() {
        val shapes = njShapes.toM3Shapes()
        assertThat(shapes.extraSmall).isEqualTo(njShapes.field)
        assertThat(shapes.small).isEqualTo(njShapes.listTile)
        assertThat(shapes.medium).isEqualTo(njShapes.codeBox)
        assertThat(shapes.large).isEqualTo(njShapes.tile)
        assertThat(shapes.largeIncreased).isEqualTo(njShapes.card)
        assertThat(shapes.extraLarge).isEqualTo(njShapes.largeContainer)
        assertThat(shapes.extraLargeIncreased).isEqualTo(njShapes.largeContainer)
        assertThat(shapes.extraExtraLarge).isEqualTo(njShapes.largeContainer)
    }

    // Sizes.

    @Test
    fun sizesEqualTheDesignLanguage() {
        with(njSizes) {
            assertThat(topBar).isEqualTo(56.dp)
            assertThat(navBar).isEqualTo(80.dp)
            assertThat(navPill).isEqualTo(DpSize(60.dp, 32.dp))
            assertThat(listRowMin).isEqualTo(64.dp)
            assertThat(leadIcon).isEqualTo(40.dp)
            assertThat(iconButton).isEqualTo(48.dp)
            assertThat(segmented).isEqualTo(40.dp)
            assertThat(chip).isEqualTo(32.dp)
            assertThat(chipHit).isEqualTo(48.dp)
            assertThat(button).isEqualTo(48.dp)
            assertThat(switchTrack).isEqualTo(DpSize(52.dp, 32.dp))
            assertThat(switchThumbOff).isEqualTo(16.dp)
            assertThat(switchThumbOn).isEqualTo(24.dp)
            assertThat(meterSegment).isEqualTo(DpSize(14.dp, 6.dp))
            assertThat(sheetHandle).isEqualTo(DpSize(36.dp, 4.dp))
            assertThat(verdictGlyphSizes)
                .containsExactly(14.dp, 16.dp, 18.dp, 22.dp, 24.dp, 28.dp, 32.dp, 40.dp, 64.dp)
                .inOrder()
            assertThat(hero).isEqualTo(128.dp)
            assertThat(heroBadge).isEqualTo(48.dp)
            assertThat(heroBadgeIcon).isEqualTo(26.dp)
            assertThat(simValueColumn).isEqualTo(92.dp)
            assertThat(checkTileMin).isEqualTo(48.dp)
        }
    }

    // Theme entry.

    @Test
    fun darkRequestSelectsTheDarkPalette() {
        assertThat(njColorsFor(dark = true)).isSameInstanceAs(njDarkColors)
        assertThat(njColorsFor(dark = true).isDark).isTrue()
    }

    private companion object {
        const val SHAPE_BOX = 1000f
    }
}
