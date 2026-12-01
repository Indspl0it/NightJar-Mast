package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription

/**
 * Gives a chart its TalkBack summary sentence and hides the parts inside it, so that TalkBack reads
 * the sentence once and nothing else.
 *
 * Build [summary] from the chart data in the current locale. It must not be blank. The sentence
 * carries the meaning that colour shows, so colour never carries meaning alone.
 */
fun Modifier.chartSummary(summary: String): Modifier {
    require(summary.isNotBlank()) { "A chart needs a summary sentence" }
    return clearAndSetSemantics { contentDescription = summary }
}

/**
 * Hides a decorative chart from TalkBack. Use it only when a parent element states the same data,
 * for example the sparkline in a SIM row.
 */
fun Modifier.decorativeChart(): Modifier = clearAndSetSemantics { }

/**
 * A Compose canvas with a TalkBack summary. Every chart in this module draws in one.
 *
 * @param summary the summary sentence, see [chartSummary].
 */
@Composable
fun ChartCanvas(summary: String, modifier: Modifier = Modifier, onDraw: DrawScope.() -> Unit) {
    Canvas(modifier = modifier.chartSummary(summary), onDraw = onDraw)
}
