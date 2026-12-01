package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.icon.NjSymbols
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.theme.NET_CHIP_ALPHA
import dev.nightjar.mast.ui.design.theme.njColorsFor
import dev.nightjar.mast.ui.design.theme.njShapes
import org.junit.Assert.assertThrows
import org.junit.Test

class KitGeometryTest {

    @Test
    fun groupedListUsesOuterCornersAtTheEndsAndInnerCornersBetween() {
        assertThat(groupedShape(0, 1, njShapes)).isEqualTo(njShapes.groupedSingle)
        assertThat(groupedShape(0, 3, njShapes)).isEqualTo(njShapes.groupedFirst)
        assertThat(groupedShape(1, 3, njShapes)).isEqualTo(njShapes.groupedMiddle)
        assertThat(groupedShape(2, 3, njShapes)).isEqualTo(njShapes.groupedLast)
    }

    @Test
    fun groupedListShapesHave24OuterAnd6InnerRadius() {
        assertThat(njShapes.groupedFirst.topStart).isEqualTo(njShapes.groupedSingle.topStart)
        assertThat(njShapes.groupedMiddle).isEqualTo(RoundedCornerShape(6.dp))
        assertThat(njShapes.groupedSingle).isEqualTo(RoundedCornerShape(26.dp))
    }

    @Test
    fun groupedShapeRejectsAnIndexOutsideTheList() {
        assertThrows(IllegalArgumentException::class.java) { groupedShape(3, 3, njShapes) }
        assertThrows(IllegalArgumentException::class.java) { groupedShape(0, 0, njShapes) }
    }

    @Test
    fun badgeHidesZeroShowsCountAndCapsAt99() {
        assertThat(badgeText(0, "99+")).isNull()
        assertThat(badgeText(-1, "99+")).isNull()
        assertThat(badgeText(3, "99+")).isEqualTo("3")
        assertThat(badgeText(99, "99+")).isEqualTo("99")
        assertThat(badgeText(100, "99+")).isEqualTo("99+")
    }

    @Test
    fun switchThumbMatchesKitGeometry() {
        val off = switchThumb(0f, LayoutDirection.Ltr)
        val on = switchThumb(1f, LayoutDirection.Ltr)
        assertThat(off).isEqualTo(SwitchThumb(centerX = 16.dp, diameter = 16.dp))
        assertThat(on).isEqualTo(SwitchThumb(centerX = 38.dp, diameter = 24.dp))
    }

    @Test
    fun switchThumbClampsTheFraction() {
        assertThat(switchThumb(2f, LayoutDirection.Ltr)).isEqualTo(switchThumb(1f, LayoutDirection.Ltr))
        assertThat(switchThumb(-1f, LayoutDirection.Ltr)).isEqualTo(switchThumb(0f, LayoutDirection.Ltr))
    }

    @Test
    fun largeFontReflowStartsAt150Percent() {
        assertThat(isLargeFont(1f)).isFalse()
        assertThat(isLargeFont(1.3f)).isFalse()
        assertThat(isLargeFont(1.5f)).isTrue()
        assertThat(isLargeFont(2f)).isTrue()
    }

    @Test
    fun networkChipIsATintOfTheNetworkColourWithTextInThatColour() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            mapOf(
                ChartNetworkType.FiveG to colors.net5G,
                ChartNetworkType.FourG to colors.net4G,
                ChartNetworkType.ThreeG to colors.net3G,
            ).forEach { (type, hue) ->
                assertThat(colors.netChipColors(type))
                    .isEqualTo(NetChipColors(hue.copy(alpha = NET_CHIP_ALPHA), hue))
            }
        }
    }

    @Test
    fun slateTwoGChipKeepsNeutralTextOnATintOfSlate() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            assertThat(colors.netChipColors(ChartNetworkType.TwoG))
                .isEqualTo(NetChipColors(colors.net2G.copy(alpha = NET_CHIP_ALPHA), colors.text2))
        }
    }

    @Test
    fun unknownNetworkChipIsNeutral() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            assertThat(colors.netChipColors(null)).isEqualTo(NetChipColors(colors.surface3, colors.text2))
        }
    }

    @Test
    fun everyNetworkTypeAndUnknownHasItsOwnLabel() {
        val labels = (ChartNetworkType.entries + listOf(null)).map { netTypeLabelRes(it) }
        assertThat(labels.toSet()).hasSize(ChartNetworkType.entries.size + 1)
    }

    @Test
    fun noKitColourIsASeverityHue() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            val severity = setOf(colors.verdictOk, colors.verdictWarn, colors.verdictBad)
            val kitColours = (ChartNetworkType.entries + listOf(null)).flatMap {
                colors.netChipColors(it).let { chip -> listOf(chip.fill, chip.content) }
            } +
                NjButtonStyle.entries.flatMap { style ->
                    colors.buttonColors(style).let { listOfNotNull(it.fill, it.content) }
                }
            assertThat(kitColours.filter { it in severity }).isEmpty()
        }
    }

    @Test
    fun buttonStylesMatchTheKit() {
        val colors = njColorsFor(true)
        assertThat(colors.buttonColors(NjButtonStyle.Primary))
            .isEqualTo(NjButtonColors(fill = colors.primary, content = colors.onPrimary))
        assertThat(colors.buttonColors(NjButtonStyle.Tonal))
            .isEqualTo(NjButtonColors(fill = colors.primaryContainer, content = colors.primary))
        assertThat(colors.buttonColors(NjButtonStyle.Secondary))
            .isEqualTo(NjButtonColors(fill = colors.surface3, content = colors.text1))
        assertThat(colors.buttonColors(NjButtonStyle.Text))
            .isEqualTo(NjButtonColors(fill = null, content = colors.primary))
    }

    @Test
    fun theOldOutlinedStyleHasNoBorderAndLooksLikeSecondary() {
        val colors = njColorsFor(true)
        assertThat(colors.buttonColors(NjButtonStyle.Outlined)).isEqualTo(colors.buttonColors(NjButtonStyle.Secondary))
    }

    @Test
    fun changeIsShowableOnlyWithAnAmountOrWhenUnchanged() {
        assertThat(isShowable(NjDelta(NjDeltaDirection.Up, "3"))).isTrue()
        assertThat(isShowable(NjDelta(NjDeltaDirection.Down, " "))).isFalse()
        assertThat(isShowable(NjDelta(NjDeltaDirection.Up, ""))).isFalse()
        assertThat(isShowable(NjDelta(NjDeltaDirection.Same, ""))).isTrue()
    }

    @Test
    fun deltaArrowsAreDistinctSymbolsForEachDirection() {
        val icons = NjDeltaDirection.entries.map { deltaIcon(it) }
        assertThat(icons.toSet()).hasSize(NjDeltaDirection.entries.size)
        assertThat(NjSymbols.names).containsAtLeastElementsIn(icons)
    }
}
