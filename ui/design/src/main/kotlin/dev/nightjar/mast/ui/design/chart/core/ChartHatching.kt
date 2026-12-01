package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** One diagonal hatch line, already clipped to its rectangle. */
@Immutable
data class HatchSegment(val start: Offset, val end: Offset)

/**
 * Distance between hatch lines in dp, measured along the x axis. The kit pattern puts the 45 degree
 * lines 4 dp apart measured across the lines, which is 4 x sqrt(2) along the x axis.
 */
const val HATCH_SPACING_DP: Float = 5.657f

/** Stroke width of hatch lines in dp (kit pattern: 1.4). */
const val HATCH_STROKE_DP: Float = 1.4f

/**
 * Diagonal hatch lines ("/") that fill [rect], [spacing] pixels apart along the x axis.
 *
 * Each line runs from lower left to upper right and is clipped to [rect], so the result draws without
 * a clip. The pattern is anchored to x + y = 0, so neighbouring unknown spans join into one pattern.
 */
fun hatchSegments(rect: Rect, spacing: Float): List<HatchSegment> {
    require(spacing > 0f) { "Hatch spacing must be positive" }
    if (rect.width <= 0f || rect.height <= 0f) return emptyList()
    val segments = ArrayList<HatchSegment>()
    // Each line is x + y = c. The first c is the first multiple of the spacing that touches the rect.
    var c = ceil((rect.left + rect.top) / spacing) * spacing
    val lastC = rect.right + rect.bottom
    while (c <= lastC) {
        val x0 = max(rect.left, c - rect.bottom)
        val x1 = min(rect.right, c - rect.top)
        if (x0 < x1) segments += HatchSegment(Offset(x0, c - x0), Offset(x1, c - x1))
        c += spacing
    }
    return segments
}

/**
 * Draws [rect] as an unknown span ("not monitored"): hatch lines in [color] (the kit uses `text4`) over
 * an optional [base] fill (the kit uses `surface2`). Pass a [base] where nothing is drawn under the
 * span, so the pattern reads as a filled grey block and not as loose lines.
 *
 * Every chart draws its [SpanState.Unknown] spans with this function and shows
 * [unknownLegendItem] in its legend.
 */
fun DrawScope.drawUnknownSpan(rect: Rect, color: Color, base: Color? = null) {
    if (rect.width <= 0f || rect.height <= 0f) return
    val spacing = HATCH_SPACING_DP * density
    val stroke = HATCH_STROKE_DP * density
    if (base != null) drawRect(base, rect.topLeft, rect.size)
    clipRect(rect.left, rect.top, rect.right, rect.bottom) {
        for (segment in hatchSegments(rect, spacing)) {
            drawLine(color = color, start = segment.start, end = segment.end, strokeWidth = stroke)
        }
    }
}
