package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** How a legend entry shows its series. */
@Immutable
sealed interface LegendSwatch {
    /** A filled square, for segments and bars. */
    @Immutable
    data class Fill(val color: Color) : LegendSwatch

    /** A short line, for line series and guides. [dashed] draws it dashed. */
    @Immutable
    data class Stroke(val color: Color, val dashed: Boolean = false) : LegendSwatch

    /** The hatch pattern of an unknown span ("not monitored"), in the theme hatch colour. */
    data object Hatched : LegendSwatch

    /** A filled dot: an incident that is a threat. */
    @Immutable
    data class Dot(val color: Color) : LegendSwatch

    /** A ring: an incident that is suspicious. */
    @Immutable
    data class Ring(val color: Color) : LegendSwatch

    /** A thin vertical tick: a NightJar change. */
    @Immutable
    data class Tick(val color: Color) : LegendSwatch

    /** Short dashes: traffic that is not encrypted. */
    @Immutable
    data class Dashes(val color: Color) : LegendSwatch
}

/** One legend entry: a swatch and its label. The label always shows, so colour never carries meaning alone. */
@Immutable
data class LegendItem(
    /** Label text, from the chart's string resources. */
    val label: String,
    /** Swatch of the series. */
    val swatch: LegendSwatch,
) {
    init {
        require(label.isNotBlank()) { "A legend entry needs a label" }
    }
}

/**
 * Legend entry for unknown spans. Every chart that can show an unknown span adds it.
 *
 * @param label the localized text "Unknown on this phone".
 */
fun unknownLegendItem(label: String): LegendItem = LegendItem(label, LegendSwatch.Hatched)

/** Legend entries for the network ramp, in ramp order, with the labels [labels] gives for each type. */
@Composable
fun networkRampLegend(types: List<ChartNetworkType>, labels: (ChartNetworkType) -> String): List<LegendItem> {
    val colors = NjMastTheme.colors
    return types.map { LegendItem(labels(it), LegendSwatch.Fill(colors.networkRampColor(it))) }
}

/** Size of a legend swatch. */
private val SwatchSize = 10.dp

/**
 * A chart legend: one swatch and label per entry. Entries wrap onto more lines at large font sizes.
 *
 * The chart summary already states the data, so TalkBack reads the labels as plain text.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChartLegend(items: List<LegendItem>, modifier: Modifier = Modifier) {
    val spacing = NjMastTheme.spacing
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(spacing.m),
        verticalArrangement = Arrangement.spacedBy(spacing.xs),
    ) {
        for (item in items) {
            LegendEntry(item)
        }
    }
}

@Composable
private fun LegendEntry(item: LegendItem) {
    val colors = NjMastTheme.colors
    val spacing = NjMastTheme.spacing
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.xs),
    ) {
        Canvas(Modifier.size(SwatchSize)) {
            when (val swatch = item.swatch) {
                is LegendSwatch.Fill -> drawRect(swatch.color)
                is LegendSwatch.Stroke -> drawLine(
                    color = swatch.color,
                    start = Offset(0f, size.height / 2f),
                    end = Offset(size.width, size.height / 2f),
                    strokeWidth = 2.dp.toPx(),
                    pathEffect = if (swatch.dashed) guideDash(density / 2f) else null,
                )
                LegendSwatch.Hatched -> drawUnknownSpan(Rect(Offset.Zero, size), colors.text4, colors.surface2)
                is LegendSwatch.Dot, is LegendSwatch.Ring, is LegendSwatch.Tick, is LegendSwatch.Dashes ->
                    drawMarkSwatch(swatch)
            }
        }
        Text(text = item.label, style = NjMastTheme.type.sub, color = colors.text2)
    }
}

/**
 * Draws the incident and encoding swatches (dot, ring, tick, dashes) into the current canvas. Shared by
 * every legend that shows [LegendSwatch] entries, so they all draw the same marks. Fill, stroke and
 * hatch swatches are drawn by the legend itself; for them this draws nothing.
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawMarkSwatch(swatch: LegendSwatch) {
    when (swatch) {
        is LegendSwatch.Dot -> drawCircle(swatch.color, radius = size.minDimension * 0.4f)
        is LegendSwatch.Ring -> drawCircle(
            swatch.color,
            radius = size.minDimension * 0.4f - 0.9.dp.toPx(),
            style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.8.dp.toPx()),
        )
        is LegendSwatch.Tick -> drawRoundRect(
            color = swatch.color,
            topLeft = Offset(size.width / 2f - 1.dp.toPx(), 0f),
            size = androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.dp.toPx()),
        )
        is LegendSwatch.Dashes -> drawLine(
            color = swatch.color,
            start = Offset(0f, size.height / 2f),
            end = Offset(size.width, size.height / 2f),
            strokeWidth = 2.dp.toPx(),
            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 2.dp.toPx())),
        )
        is LegendSwatch.Fill, is LegendSwatch.Stroke, LegendSwatch.Hatched -> Unit
    }
}
