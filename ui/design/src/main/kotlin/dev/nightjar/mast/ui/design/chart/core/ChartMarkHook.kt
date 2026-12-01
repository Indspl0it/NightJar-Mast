package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import dev.nightjar.mast.ui.design.budget.RecordChartMark
import dev.nightjar.mast.ui.design.budget.severityHue
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Severity of the one chart mark. An all-clear result never needs a chart mark. */
enum class ChartMarkLevel {
    /** Suspicious. */
    Warn,

    /** Threat. */
    Bad,
}

/** The one chart element that gets the severity colour, by its index in the chart data. */
@Immutable
data class ChartMarkSelection(
    /** Index of the marked element in the list given to [selectChartMark]. */
    val index: Int,
    /** Severity of the mark. */
    val level: ChartMarkLevel,
)

/**
 * Picks the one element of [items] that gets the chart mark: the most severe one, and the first of
 * those when several have the same severity. Returns null when no element has a severity.
 *
 * Charts call this once per chart instance, so a chart has at most one severity mark.
 */
fun <T> selectChartMark(items: List<T>, levelOf: (T) -> ChartMarkLevel?): ChartMarkSelection? {
    var best: ChartMarkSelection? = null
    for ((index, item) in items.withIndex()) {
        val level = levelOf(item) ?: continue
        val current = best
        if (current == null || level.ordinal > current.level.ordinal) best = ChartMarkSelection(index, level)
    }
    return best
}

/**
 * The hook that turns a chart mark level into a colour. It is the only path from a chart to the
 * severity hues.
 *
 * The colour-budget check of this module provides its own hook through [LocalChartMarkHook], to count
 * the marks on a screen.
 */
internal fun interface ChartMarkHook {
    /** Colour for a mark of [level] in the palette [colors]. */
    fun colorFor(level: ChartMarkLevel, colors: NjColors): Color
}

/**
 * Default hook: both levels use the one `chartMark` token. The level changes the shape, not the
 * colour: a threat is a filled dot, suspicious is a ring (see `drawIncidentMark`).
 */
internal val DefaultChartMarkHook = ChartMarkHook { _, colors -> colors.chartMark }

/** The chart mark hook in use. Only this module can replace it. */
internal val LocalChartMarkHook = staticCompositionLocalOf { DefaultChartMarkHook }

/**
 * Colours for one chart instance: the mark colour for the selected element, the neutral colour the
 * chart gives for every other element.
 */
@Stable
class ChartMarkColors internal constructor(
    /** The marked element, or null when the chart has no mark. */
    val selection: ChartMarkSelection?,
    private val markColor: Color,
) {
    /** Colour for the element at [index]: the mark colour when it is the selected element, else [neutral]. */
    fun colorFor(index: Int, neutral: Color): Color =
        if (selection != null && selection.index == index) markColor else neutral

    /** True when the element at [index] carries the chart mark. */
    fun isMarked(index: Int): Boolean = selection != null && selection.index == index
}

/** Resolves [selection] to [ChartMarkColors] through [hook]. */
internal fun chartMarkColors(selection: ChartMarkSelection?, colors: NjColors, hook: ChartMarkHook): ChartMarkColors =
    ChartMarkColors(selection, selection?.let { hook.colorFor(it.level, colors) } ?: Color.Unspecified)

/** Mark colours for one chart instance with the current theme and chart mark hook. */
@Composable
fun rememberChartMarkColors(selection: ChartMarkSelection?): ChartMarkColors {
    val colors = NjMastTheme.colors
    val hook = LocalChartMarkHook.current
    RecordChartMark(selection?.level?.severityHue())
    return remember(selection, colors, hook) { chartMarkColors(selection, colors, hook) }
}
