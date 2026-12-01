package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/**
 * The legend swatch of the incident mark that a chart draws: a filled dot for [ChartMarkLevel.Bad], a
 * ring for [ChartMarkLevel.Warn], in the chart mark colour.
 *
 * Feature modules cannot read the severity colours, so a legend gets its mark swatch here. The colour
 * comes through the same chart mark hook as the chart, so the legend always matches the mark. The
 * swatch only explains the mark of the chart next to it: it does not count as one more mark in the
 * colour budget.
 */
@Composable
fun incidentMarkSwatch(level: ChartMarkLevel): LegendSwatch {
    val colors = NjMastTheme.colors
    val hook = LocalChartMarkHook.current
    return remember(level, colors, hook) {
        val color = hook.colorFor(level, colors)
        if (level == ChartMarkLevel.Bad) LegendSwatch.Dot(color) else LegendSwatch.Ring(color)
    }
}
