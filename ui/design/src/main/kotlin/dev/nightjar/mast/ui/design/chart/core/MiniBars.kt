package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Mini bar geometry: a fixed box so every tile of a row draws the same chart size. */
private val MINI_BARS_WIDTH = 76.dp
private val MINI_BARS_HEIGHT = 30.dp
private val MINI_BAR_MIN = 2.dp

/** Above this many bars the gap between bars is 1 dp, below it 2 dp. */
private const val DENSE_BARS = 12

/**
 * A small bar chart of [values], oldest first, for a stat tile. Bars use `text3`; the bar at
 * [currentIndex] (now) uses `primary`. A zero draws a short `outline` tick so the baseline reads.
 * Bars after [currentIndex] are in the future and draw nothing. The bars run right to left in an RTL
 * layout. The caller gives the TalkBack sentence.
 */
@Composable
fun MiniBars(
    values: List<Long>,
    currentIndex: Int,
    modifier: Modifier = Modifier,
    width: Dp = MINI_BARS_WIDTH,
    height: Dp = MINI_BARS_HEIGHT,
) {
    val colors = NjMastTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier.size(width, height)) {
        if (values.isEmpty()) return@Canvas
        val count = values.size
        val gap = (if (count > DENSE_BARS) 1.dp else 2.dp).toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(1f)
        val max = values.maxOrNull()?.coerceAtLeast(1L) ?: 1L
        val minHeight = MINI_BAR_MIN.toPx()
        val radius = CornerRadius(minOf(barWidth / 2f, 2.dp.toPx()))
        values.forEachIndexed { index, value ->
            if (currentIndex >= 0 && index > currentIndex) return@forEachIndexed
            val slot = if (rtl) count - 1 - index else index
            val x = slot * (barWidth + gap)
            val barHeight = if (value <= 0L) minHeight else (size.height * value / max).coerceAtLeast(minHeight)
            val color = when {
                value <= 0L -> colors.outline
                index == currentIndex -> colors.primary
                else -> colors.text3
            }
            drawRoundRect(
                color = color,
                topLeft = Offset(x, size.height - barHeight),
                size = Size(barWidth, barHeight),
                cornerRadius = radius,
            )
        }
    }
}
