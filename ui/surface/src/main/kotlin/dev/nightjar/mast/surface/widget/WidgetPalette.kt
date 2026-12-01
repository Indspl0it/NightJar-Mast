package dev.nightjar.mast.ui.surface.widget

import androidx.compose.ui.graphics.Color
import androidx.glance.color.ColorProvider
import androidx.glance.unit.ColorProvider
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.njColors
import dev.nightjar.mast.ui.design.theme.verdictShapeColor
import dev.nightjar.mast.ui.surface.tile.TileIcon
import dev.nightjar.mast.ui.surface.tile.TileWord

/**
 * The colours of the widget, in one place. They come from the NjMastTheme palettes, with the light
 * and the dark value of each token, because the launcher draws the widget in either theme.
 *
 * Colour budget: the verdict shape at the top is the one severity mark. Every other mark (the SIM
 * row shapes, the chips, the text) is neutral. The network type text uses the network-type ramp,
 * which never reuses a severity hue.
 */
internal object WidgetPalette {
    private val day: NjColors = njColors(dark = false)
    private val night: NjColors = njColors(dark = true)

    private fun token(pick: (NjColors) -> Color): ColorProvider = ColorProvider(day = pick(day), night = pick(night))

    /** The widget background. */
    val background: ColorProvider = token { it.bg }

    /** The main text. */
    val text: ColorProvider = token { it.text1 }

    /** Secondary text and the SIM row shapes. */
    val textSecondary: ColorProvider = token { it.text2 }

    /** The fill of the SIM chip and the health chip. */
    val chip: ColorProvider = token { it.surface3 }

    /** The glyph kind of the top verdict shape. A shape that is not known is neutral. */
    internal fun kindOf(icon: TileIcon, word: TileWord): VerdictKind = when (icon) {
        TileIcon.CIRCLE -> VerdictKind.Ok
        TileIcon.TRIANGLE -> if (word == TileWord.INFO) VerdictKind.Info else VerdictKind.Warn
        TileIcon.BURST -> VerdictKind.Bad
        TileIcon.UNKNOWN -> VerdictKind.Info
    }

    /** The colour of the top verdict shape: the one severity mark of the widget. */
    fun mark(icon: TileIcon, word: TileWord): ColorProvider {
        val kind = kindOf(icon, word)
        return token { it.verdictShapeColor(kind) }
    }

    /** The network-type ramp colour of [net], or the secondary text colour when it has none. */
    fun net(net: WidgetNet): ColorProvider {
        val ramp = rampOf(net) ?: return textSecondary
        return token { it.networkRampColor(ramp) }
    }

    internal fun rampOf(net: WidgetNet): ChartNetworkType? = when (net) {
        WidgetNet.FIVE_G -> ChartNetworkType.FiveG
        WidgetNet.FOUR_G -> ChartNetworkType.FourG
        WidgetNet.THREE_G -> ChartNetworkType.ThreeG
        WidgetNet.TWO_G -> ChartNetworkType.TwoG
        WidgetNet.SATELLITE, WidgetNet.WIFI_CALLING, WidgetNet.NO_SERVICE, WidgetNet.NOT_KNOWN -> null
    }
}
