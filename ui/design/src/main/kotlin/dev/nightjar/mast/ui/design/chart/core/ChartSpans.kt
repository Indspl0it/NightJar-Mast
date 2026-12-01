package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Immutable
import kotlin.math.floor

/**
 * State of one chart span. Every chart accepts [Unknown] and draws it hatched with the legend
 * "Unknown on this phone". An unknown state is never hidden and never guessed.
 */
@Immutable
sealed interface SpanState<out T> {
    /** The phone reported [value] for this span. */
    @Immutable
    data class Known<out T>(val value: T) : SpanState<T>

    /** The phone did not report a value for this span. */
    data object Unknown : SpanState<Nothing>
}

/** A time span with one state, for example "5G from 08:00 to 14:02". End is exclusive. */
@Immutable
data class ChartSpan<out T>(
    /** First instant, epoch milliseconds. */
    val startMillis: Long,
    /** Instant after the last instant, epoch milliseconds. */
    val endMillis: Long,
    /** State for the whole span. */
    val state: SpanState<T>,
) {
    init {
        require(endMillis >= startMillis) { "Span must not end before it starts" }
    }
}

/**
 * Run-length encodes fixed-step rollups into spans, so that a chart draws a few spans and not 1 440
 * one-minute cells.
 *
 * @param startMillis start of the first rollup.
 * @param stepMillis length of each rollup, for example 60 000 for one minute.
 * @param states one state per rollup, in time order.
 */
fun <T> spansFromRollups(startMillis: Long, stepMillis: Long, states: List<SpanState<T>>): List<ChartSpan<T>> {
    require(stepMillis > 0) { "Rollup step must be positive" }
    val spans = ArrayList<ChartSpan<T>>()
    var runStart = 0
    for (i in 1..states.size) {
        if (i == states.size || states[i] != states[runStart]) {
            spans += ChartSpan(
                startMillis = startMillis + runStart * stepMillis,
                endMillis = startMillis + i * stepMillis,
                state = states[runStart],
            )
            runStart = i
        }
    }
    return spans
}

/**
 * Sorts [spans] by start, joins neighbours with the same state, and fills each gap longer than
 * [maxGapMillis] with an [SpanState.Unknown] span.
 *
 * Gaps up to [maxGapMillis] are closed: the earlier span is extended to the start of the next one.
 * Overlapping spans are cut, so the later span starts where the earlier one ends.
 */
fun <T> coalesceSpans(spans: List<ChartSpan<T>>, maxGapMillis: Long = 0): List<ChartSpan<T>> {
    require(maxGapMillis >= 0) { "Gap tolerance must not be negative" }
    val out = ArrayList<ChartSpan<T>>()
    for (raw in spans.sortedBy { it.startMillis }) {
        val last = out.lastOrNull()
        if (last == null) {
            out += raw
            continue
        }
        // Cut an overlap so that spans never draw on top of each other.
        val span = if (raw.startMillis < last.endMillis) {
            if (raw.endMillis <= last.endMillis) continue
            raw.copy(startMillis = last.endMillis)
        } else {
            raw
        }
        val gap = span.startMillis - last.endMillis
        when {
            gap > maxGapMillis -> {
                val unknown = ChartSpan<T>(last.endMillis, span.startMillis, SpanState.Unknown)
                appendJoined(out, unknown)
                appendJoined(out, span)
            }
            else -> {
                // Close a short gap by extending the earlier span.
                if (gap > 0) out[out.lastIndex] = last.copy(endMillis = span.startMillis)
                appendJoined(out, span)
            }
        }
    }
    return out
}

/** Appends [span] to [out], or extends the last span when it has the same state and touches [span]. */
private fun <T> appendJoined(out: MutableList<ChartSpan<T>>, span: ChartSpan<T>) {
    val last = out.lastOrNull()
    if (last != null && last.state == span.state && last.endMillis == span.startMillis) {
        out[out.lastIndex] = last.copy(endMillis = span.endMillis)
    } else {
        out += span
    }
}

/**
 * A line in pixel space: x values in ascending order and their y values.
 *
 * Both arrays have the same size.
 */
@Immutable
class PixelPolyline(
    /** X positions in pixels, ascending. */
    val x: FloatArray,
    /** Y positions in pixels. */
    val y: FloatArray,
) {
    init {
        require(x.size == y.size) { "x and y must have the same size" }
    }

    /** Number of points. */
    val size: Int get() = x.size
}

/**
 * Reduces [line] to at most four points per whole-pixel column: first, minimum, maximum and last.
 *
 * The drawn shape stays the same, and a 1 440-point day line drops to a few hundred points on a phone
 * screen. Input x values must be ascending.
 */
fun decimateByColumn(line: PixelPolyline): PixelPolyline {
    val n = line.size
    if (n <= 2) return line
    val outX = FloatArray(n)
    val outY = FloatArray(n)
    var count = 0
    var i = 0
    while (i < n) {
        val column = floor(line.x[i]).toInt()
        var end = i
        while (end + 1 < n && floor(line.x[end + 1]).toInt() == column) end++
        if (end - i < 4) {
            for (k in i..end) {
                outX[count] = line.x[k]
                outY[count] = line.y[k]
                count++
            }
        } else {
            var minIndex = i
            var maxIndex = i
            for (k in i..end) {
                if (line.y[k] < line.y[minIndex]) minIndex = k
                if (line.y[k] > line.y[maxIndex]) maxIndex = k
            }
            // Keep the four points in their original order.
            val keep = sortedSetOf(i, minIndex, maxIndex, end)
            for (k in keep) {
                outX[count] = line.x[k]
                outY[count] = line.y[k]
                count++
            }
        }
        i = end + 1
    }
    return PixelPolyline(outX.copyOf(count), outY.copyOf(count))
}
