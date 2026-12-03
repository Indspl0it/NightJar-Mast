package dev.nightjar.mast.ui.design.component.verdict

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.component.kit.NjDelta
import dev.nightjar.mast.ui.design.component.kit.NjDeltaDirection
import dev.nightjar.mast.ui.design.component.kit.deltaIcon
import dev.nightjar.mast.ui.design.component.kit.isShowable
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/*
 * Kit stat tile geometry (`.tiles .t` on the Timeline and Monitoring mockups): `surface1`, 14 dp
 * padding (13 dp at the bottom), a 24 sp tabular value with a 13 sp `text3` unit, the label 8 dp under
 * it in 13 sp `text2`.
 */
private val TILE_PADDING_SIDE = 14.dp
private val TILE_PADDING_TOP = 14.dp
private val TILE_PADDING_BOTTOM = 13.dp
private val TILE_LABEL_GAP = 8.dp
private val TILE_LINE_GAP = 6.dp
private val TILE_ICON = 16.dp
private val TREND_ICON = 14.dp
private const val TILE_VALUE_SIZE = 24
private const val TILE_VALUE_LINE = 28

/* From this font scale the unit sits under the value, so a value never breaks inside a number. */
private const val STACK_FONT_SCALE = 1.3f

/**
 * A stat tile (kit `.tiles .t`): the [value] first in 24 sp with its [unit] in `text3`, then the
 * [label] in `text2`, then an optional week-on-week [trend] in `text3`, an optional small [chart] and an
 * optional [note] line. An optional [icon] sits before the label in `text3`. No fill colour and no
 * glyph carries severity.
 *
 * The tile is one `surface1` block with [shape] corners. In a row of tiles, pass the grouped shapes
 * (26 dp outer, 6 dp inner corners) so the tiles read as one group, as the mockups draw them.
 *
 * Not measured: a null or blank [value] shows "—" and an explanation line ([notMeasuredReason], or
 * "Not measured on this phone." when that is null or blank). The trend and chart are not shown then,
 * because there is no data behind them.
 *
 * TalkBack reads one item: label, value and unit, trend, chart summary, note. A chart always comes with
 * its summary sentence in one [MetricChart]; a chart with a blank summary is not shown.
 *
 * @param label what the tile measures, for example "Restarts · 7 days".
 * @param value the formatted value, for example "1", or null when not measured.
 * @param unit the unit after the value, for example "h". Null or blank shows none.
 * @param trend the change against last week, or null.
 * @param chart an optional small chart under the label, with its TalkBack sentence.
 * @param icon an optional icon name from the bundled symbol set.
 * @param note an optional line at the bottom, for example "per day".
 * @param notMeasuredReason why there is no value, for example "Needs the boot module."
 * @param shape the corners of the tile.
 * @param chartAtEnd true puts the [chart] at the top end of the tile, with the trend and the note under
 *   it, instead of under the label.
 */
@Composable
fun MetricTile(
    label: String,
    value: String?,
    unit: String?,
    trend: NjDelta?,
    modifier: Modifier = Modifier,
    chart: MetricChart? = null,
    icon: String? = null,
    note: String? = null,
    notMeasuredReason: String? = null,
    shape: Shape = NjMastTheme.shapes.tile,
    chartAtEnd: Boolean = false,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measured = !value.isNullOrBlank()
    val shownUnit = unit?.trim()?.takeIf { it.isNotEmpty() }
    val shownTrend = trend?.takeIf { measured && isShowable(it) }
    val reason = notMeasuredReason?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.design_verdict_metric_not_measured)
    val line = if (measured) note?.takeIf { it.isNotBlank() } else reason
    val valueSpoken = when {
        !measured -> stringResource(R.string.design_verdict_metric_not_measured_word)
        shownUnit != null -> stringResource(R.string.design_verdict_metric_value_unit, value.orEmpty(), shownUnit)
        else -> value.orEmpty()
    }
    val trendSpoken = shownTrend?.let { trendSentence(it) }
    val shownChart = chart?.takeIf { measured && it.summary.isNotBlank() }
    val head = if (label.isBlank()) {
        valueSpoken
    } else {
        stringResource(R.string.design_verdict_metric_label, label.trim(), valueSpoken)
    }
    val spoken = spokenLabel(head, trendSpoken, shownChart?.summary, line)
    if (chartAtEnd && shownChart != null) {
        SideChartTile(label, value.orEmpty(), shownUnit, shownTrend, shownChart, icon, line, shape, spoken, modifier)
        return
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface1)
            .clearAndSetSemantics { contentDescription = spoken }
            .padding(start = TILE_PADDING_SIDE, end = TILE_PADDING_SIDE, top = TILE_PADDING_TOP, bottom = TILE_PADDING_BOTTOM),
    ) {
        val valueText = if (measured) value.orEmpty() else stringResource(R.string.design_kit_no_value)
        // A number reads left to right in every language, so a minus sign stays before the digits.
        val valueStyle = type.bigNumber.copy(
            fontSize = TILE_VALUE_SIZE.sp,
            lineHeight = TILE_VALUE_LINE.sp,
            textDirection = TextDirection.Ltr,
        )
        if (LocalDensity.current.fontScale >= STACK_FONT_SCALE) {
            Text(text = valueText, style = valueStyle, color = colors.text1)
            if (measured && shownUnit != null) Text(text = shownUnit, style = type.sub, color = colors.text3)
        } else {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = valueText,
                    style = valueStyle,
                    color = colors.text1,
                    // Without fill, a short value keeps its width; a long one wraps instead of pushing the unit out.
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (measured && shownUnit != null) {
                    Text(text = shownUnit, style = type.sub, color = colors.text3, modifier = Modifier.padding(bottom = 3.dp))
                }
            }
        }
        if (label.isNotBlank()) {
            Row(
                modifier = Modifier.padding(top = TILE_LABEL_GAP),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!icon.isNullOrBlank()) {
                    NjSymbol(name = icon, contentDescription = null, color = colors.text3, size = TILE_ICON)
                }
                Text(text = label.trim(), style = type.sub, color = colors.text2, modifier = Modifier.weight(1f, fill = false))
            }
        }
        // The trend has its own line: next to the label a narrow tile squeezed it to one letter per line.
        if (shownTrend != null) {
            Row(
                modifier = Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                NjSymbol(
                    name = deltaIcon(shownTrend.direction),
                    contentDescription = null,
                    color = colors.text3,
                    size = TREND_ICON,
                )
                Text(
                    text = trendText(shownTrend),
                    style = type.sub,
                    color = colors.text3,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        if (shownChart != null) {
            Row(modifier = Modifier.padding(top = TILE_LINE_GAP)) { shownChart.content() }
        }
        if (line != null) {
            Text(
                text = line,
                style = type.sub,
                color = colors.text3,
                modifier = Modifier.padding(top = TILE_LINE_GAP),
            )
        }
    }
}

/**
 * The tile with its chart at the end: value and label at the start, the chart at the top end with the
 * trend and the note under it, so the tile has no empty half.
 */
@Composable
private fun SideChartTile(
    label: String,
    value: String,
    unit: String?,
    trend: NjDelta?,
    chart: MetricChart,
    icon: String?,
    note: String?,
    shape: Shape,
    spoken: String,
    modifier: Modifier,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val valueStyle = type.bigNumber.copy(
        fontSize = TILE_VALUE_SIZE.sp,
        lineHeight = TILE_VALUE_LINE.sp,
        textDirection = TextDirection.Ltr,
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface1)
            .clearAndSetSemantics { contentDescription = spoken }
            .padding(start = TILE_PADDING_SIDE, end = TILE_PADDING_SIDE, top = TILE_PADDING_TOP, bottom = TILE_PADDING_BOTTOM),
        horizontalArrangement = Arrangement.spacedBy(TILE_LINE_GAP),
    ) {
        Column(Modifier.weight(1f)) {
            if (LocalDensity.current.fontScale >= STACK_FONT_SCALE) {
                Text(text = value, style = valueStyle, color = colors.text1)
                if (unit != null) Text(text = unit, style = type.sub, color = colors.text3)
            } else {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = value, style = valueStyle, color = colors.text1, modifier = Modifier.weight(1f, fill = false))
                    if (unit != null) {
                        Text(text = unit, style = type.sub, color = colors.text3, modifier = Modifier.padding(bottom = 3.dp))
                    }
                }
            }
            if (label.isNotBlank()) {
                Row(
                    modifier = Modifier.padding(top = TILE_LABEL_GAP),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!icon.isNullOrBlank()) {
                        NjSymbol(name = icon, contentDescription = null, color = colors.text3, size = TILE_ICON)
                    }
                    Text(text = label.trim(), style = type.sub, color = colors.text2)
                }
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Box(Modifier.padding(top = 4.dp)) { chart.content() }
            if (trend != null) {
                Row(
                    modifier = Modifier.padding(top = TILE_LABEL_GAP),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    NjSymbol(name = deltaIcon(trend.direction), contentDescription = null, color = colors.text3, size = TREND_ICON)
                    Text(text = trendText(trend), style = type.sub, color = colors.text3, maxLines = 1)
                }
            }
            if (note != null) {
                Text(
                    text = note,
                    style = type.sub,
                    color = colors.text3,
                    maxLines = 1,
                    modifier = Modifier.padding(top = if (trend != null) 2.dp else TILE_LABEL_GAP),
                )
            }
        }
    }
}

/**
 * A small chart for [MetricTile] and its TalkBack [summary] sentence. They are one pair: the tile shows
 * [content] only when [summary] is not blank.
 */
@Immutable
class MetricChart(val summary: String, val content: @Composable () -> Unit)

@Composable
private fun trendText(delta: NjDelta): String = when (delta.direction) {
    NjDeltaDirection.Same -> stringResource(R.string.design_kit_delta_same)
    else -> stringResource(R.string.design_kit_delta_from_last_week, delta.amount)
}

@Composable
private fun trendSentence(delta: NjDelta): String = when (delta.direction) {
    NjDeltaDirection.Up -> stringResource(R.string.design_kit_delta_up_cd, delta.amount)
    NjDeltaDirection.Down -> stringResource(R.string.design_kit_delta_down_cd, delta.amount)
    NjDeltaDirection.Same -> stringResource(R.string.design_kit_delta_same)
}
