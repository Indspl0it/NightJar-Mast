package dev.nightjar.mast.research.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.max
import kotlin.math.min

/** Pure geometry of [RateBars], so tests can check it. */
internal object RateColumns {
    /**
     * [totals] cut into at most [columns] columns. A column takes the largest known bin of its bins,
     * and is unknown only when every bin of it is unknown. Order is kept.
     */
    fun decimate(totals: List<Int?>, columns: Int): List<Int?> {
        if (totals.isEmpty() || columns <= 0) return emptyList()
        if (totals.size <= columns) return totals
        return List(columns) { column ->
            val from = (column.toLong() * totals.size / columns).toInt()
            val to = max(from + 1, ((column + 1).toLong() * totals.size / columns).toInt())
            var best: Int? = null
            for (index in from until min(to, totals.size)) {
                val value = totals[index] ?: continue
                if (best == null || value > best) best = value
            }
            best
        }
    }
}

/**
 * Filled bars of the message rate on a scale from 0 to the largest bin. A bin that was not counted
 * draws as a faint stub, never as a zero bar. The geometry is computed once for each data and size,
 * and the bins are cut to the pixel columns, so a long series stays cheap to draw.
 */
@Composable
fun RateBars(
    totals: List<Int?>,
    summary: String,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
) {
    val colors = NjMastTheme.colors
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .semantics { contentDescription = summary }
            .drawWithCache {
                val gap = GAP.toPx()
                val minBar = MIN_BAR.toPx()
                val columns = max(1, ((size.width + gap) / (minBar + gap)).toInt())
                val cells = RateColumns.decimate(totals, columns)
                val top = max(1, cells.maxOfOrNull { it ?: 0 } ?: 0)
                val slot = if (cells.isEmpty()) 0f else size.width / cells.size
                val barWidth = max(1f, slot - gap)
                val corner = CornerRadius(min(barWidth / 2f, CORNER.toPx()))
                val stub = STUB.toPx()
                onDrawBehind {
                    cells.forEachIndexed { index, value ->
                        val x = index * slot
                        if (value == null) {
                            drawRoundRect(colors.surface3, Offset(x, size.height - stub), Size(barWidth, stub), corner)
                        } else {
                            val barHeight = max(stub, size.height * value / top)
                            drawRoundRect(colors.text2, Offset(x, size.height - barHeight), Size(barWidth, barHeight), corner)
                        }
                    }
                }
            },
    )
}

private val GAP = 1.dp
private val MIN_BAR = 3.dp
private val CORNER = 1.5.dp
private val STUB = 2.dp
