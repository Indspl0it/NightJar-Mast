package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.ui.graphics.Color
import dev.nightjar.mast.ui.design.theme.NjColors

/** Network types that charts colour with the network ramp. */
enum class ChartNetworkType {
    /** 5G. */
    FiveG,

    /** 4G. */
    FourG,

    /** 3G. */
    ThreeG,

    /** 2G. */
    TwoG,
}

/**
 * Ramp colour for [type]. The ramp never uses a severity hue, and 2G is slate.
 *
 * A network type the phone did not report is not a ramp colour. Draw it with [drawUnknownSpan].
 */
fun NjColors.networkRampColor(type: ChartNetworkType): Color = when (type) {
    ChartNetworkType.FiveG -> net5G
    ChartNetworkType.FourG -> net4G
    ChartNetworkType.ThreeG -> net3G
    ChartNetworkType.TwoG -> net2G
}
