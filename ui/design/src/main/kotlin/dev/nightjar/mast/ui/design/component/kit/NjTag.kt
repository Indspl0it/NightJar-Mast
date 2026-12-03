package dev.nightjar.mast.ui.design.component.kit

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.budget.SeverityRole
import dev.nightjar.mast.ui.design.budget.SeverityRoleScope
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NET_CHIP_ALPHA
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Kit tag geometry (kit.css .n-tag): 24 dp high, 10 dp side padding, 6 dp gap. */
private val TAG_HEIGHT = 24.dp
private val TAG_PADDING = 10.dp
private val TAG_GAP = 6.dp

/**
 * Kit tag (kit.css `.n-tag`): neutral `surface3` background, `tag` text style.
 *
 * The background is always neutral. A tag never gets a severity fill. [emphasis] changes only the
 * text from `text2` to `text1`, as the kit does for verdict tags. A verdict glyph goes in [leading].
 * A blank [text] draws nothing, so no empty grey pill appears.
 */
@Composable
fun NjTag(
    text: String,
    modifier: Modifier = Modifier,
    emphasis: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    if (text.isBlank()) return
    val colors = NjMastTheme.colors
    Row(
        modifier = modifier
            .heightIn(min = TAG_HEIGHT)
            .background(colors.surface3, NjMastTheme.shapes.tag)
            .padding(horizontal = TAG_PADDING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TAG_GAP),
    ) {
        if (leading != null) SeverityRoleScope(SeverityRole.TopMark, leading)
        Text(
            text = text,
            style = NjMastTheme.type.tag,
            color = if (emphasis) colors.text1 else colors.text2,
        )
    }
}

/** Fill and text colours of the network type chip. */
internal data class NetChipColors(val fill: Color, val content: Color)

/**
 * Colours of the network chip for [type]: a soft tint of the network colour (about 16 %) with text in
 * the network colour, fully round. 2G is slate, so its text is `text2`. No hue is a severity hue. An
 * unknown type (null) is neutral: `surface3` with `text2`.
 */
internal fun NjColors.netChipColors(type: ChartNetworkType?): NetChipColors {
    if (type == null) return NetChipColors(fill = surface3, content = text2)
    val hue = networkRampColor(type)
    val content = if (type == ChartNetworkType.TwoG) text2 else hue
    return NetChipColors(fill = hue.copy(alpha = NET_CHIP_ALPHA), content = content)
}

/** Label of the network chip for [type]. Null is the "unknown" label. */
@StringRes
internal fun netTypeLabelRes(type: ChartNetworkType?): Int = when (type) {
    ChartNetworkType.FiveG -> R.string.design_kit_net_5g
    ChartNetworkType.FourG -> R.string.design_kit_net_4g
    ChartNetworkType.ThreeG -> R.string.design_kit_net_3g
    ChartNetworkType.TwoG -> R.string.design_kit_net_2g
    null -> R.string.design_kit_net_unknown
}

/* Kit network chip geometry: 24 dp high, 36 dp minimum width, 10 dp side padding, fully round. */
private val NET_HEIGHT = 24.dp
private val NET_MIN_WIDTH = 36.dp
private val NET_PADDING = 10.dp

/**
 * Kit network type chip (kit.css `.n-net`): the network ramp colour as background, 20 dp high,
 * `netType` text.
 *
 * The text uses `onPrimary`. In the dark theme that is the dark accent ink (`acc-ink`). In the light
 * theme it is white, because the light ramp is dark. A null [type] means the phone did not report
 * the network type: the chip is neutral and reads "Unknown". TalkBack reads "Network type <label>".
 */
@Composable
fun NjNetTypeChip(
    type: ChartNetworkType?,
    modifier: Modifier = Modifier,
    band: String? = null,
) {
    val chip = NjMastTheme.colors.netChipColors(type)
    val typeLabel = stringResource(netTypeLabelRes(type))
    // A band, when the radio reported one, follows the type: "5G n78".
    val label = if (band.isNullOrBlank()) typeLabel else "$typeLabel $band"
    val description = stringResource(R.string.design_kit_net_type_cd, label)
    Box(
        modifier = modifier
            .heightIn(min = NET_HEIGHT)
            .widthIn(min = NET_MIN_WIDTH)
            .background(chip.fill, NjMastTheme.shapes.netTypeChip)
            .padding(horizontal = NET_PADDING)
            .clearAndSetSemantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, style = NjMastTheme.type.netType, color = chip.content)
    }
}
