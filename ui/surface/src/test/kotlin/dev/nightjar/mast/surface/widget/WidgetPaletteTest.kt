package dev.nightjar.mast.ui.surface.widget

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.surface.tile.TileIcon
import dev.nightjar.mast.ui.surface.tile.TileWord
import org.junit.Test

class WidgetPaletteTest {

    @Test
    fun theTopShapeTakesTheVerdictColour() {
        assertThat(WidgetPalette.kindOf(TileIcon.CIRCLE, TileWord.ALL_CLEAR)).isEqualTo(VerdictKind.Ok)
        assertThat(WidgetPalette.kindOf(TileIcon.TRIANGLE, TileWord.WORTH_A_LOOK)).isEqualTo(VerdictKind.Warn)
        assertThat(WidgetPalette.kindOf(TileIcon.BURST, TileWord.LIKELY_ATTACK)).isEqualTo(VerdictKind.Bad)
    }

    @Test
    fun infoAndNotKnownAreNeutral() {
        assertThat(WidgetPalette.kindOf(TileIcon.TRIANGLE, TileWord.INFO)).isEqualTo(VerdictKind.Info)
        assertThat(WidgetPalette.kindOf(TileIcon.UNKNOWN, TileWord.NOT_KNOWN)).isEqualTo(VerdictKind.Info)
        assertThat(WidgetPalette.kindOf(TileIcon.UNKNOWN, TileWord.LIMITED)).isEqualTo(VerdictKind.Info)
    }

    @Test
    fun networkTypesUseTheRampOrNoColour() {
        assertThat(WidgetPalette.rampOf(WidgetNet.FIVE_G)).isEqualTo(ChartNetworkType.FiveG)
        assertThat(WidgetPalette.rampOf(WidgetNet.TWO_G)).isEqualTo(ChartNetworkType.TwoG)
        assertThat(WidgetPalette.rampOf(WidgetNet.NOT_KNOWN)).isNull()
        assertThat(WidgetPalette.net(WidgetNet.NOT_KNOWN)).isSameInstanceAs(WidgetPalette.textSecondary)
    }
}
