package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** One labelled tick on a chart axis. [position] is in pixels along the axis. */
@Immutable
data class AxisTick(
    /** Pixel position along the axis. */
    val position: Float,
    /** Label text. Empty for a tick that has a grid line but no label. */
    val label: String,
)

/** Upper bound on the number of time ticks one call returns. */
private const val MAX_TIME_TICKS = 1_000

/**
 * Ticks every [step] across the window of [scale], aligned to local midnight in [zone].
 *
 * A 6-hour step over one day gives 00, 06, 12, 18 and the closing 00. A 2-minute step gives ticks on
 * even minutes. Both window ends are included when they fall on a step.
 *
 * Ticks are local wall-clock times, not fixed intervals of elapsed time. On a daylight saving change:
 * - The ticks keep their wall-clock labels, so on a 23-hour or 25-hour day the pixel gap between
 *   ticks around the change is shorter or longer than the others.
 * - A tick time that does not exist (clocks go forward) moves later by the length of the gap, as
 *   [java.time.LocalDateTime.atZone] resolves it. Its label shows the moved time.
 * - A tick time that occurs twice (clocks go back) uses the earlier offset, so it gets one tick only.
 *
 * @param label formats the local time of each tick, for example with [AxisLabels.hour].
 */
fun timeTicks(
    scale: TimeScale,
    step: Duration,
    zone: ZoneId,
    label: (ZonedDateTime) -> String,
): List<AxisTick> {
    require(!step.isNegative && !step.isZero) { "Tick step must be positive" }
    val start = Instant.ofEpochMilli(scale.startMillis).atZone(zone)
    val midnight = start.toLocalDate().atStartOfDay()
    val stepMillis = step.toMillis()
    val sinceMidnight = Duration.between(midnight.atZone(zone).toInstant(), start.toInstant()).toMillis()
    // Index of the first step at or after the window start.
    var index = Math.floorDiv(sinceMidnight + stepMillis - 1, stepMillis)
    val ticks = ArrayList<AxisTick>()
    while (ticks.size < MAX_TIME_TICKS) {
        val local = midnight.plus(step.multipliedBy(index))
        val time = local.atZone(zone)
        val millis = time.toInstant().toEpochMilli()
        if (millis > scale.endMillis) break
        if (millis >= scale.startMillis) ticks += AxisTick(scale.map(millis), label(time))
        index++
    }
    return ticks
}

/**
 * Adds the [now] tick, for example "now" on the Status day strip, and removes every other tick closer
 * than [minGap] pixels to it, so that labels do not overlap. The result is in position order.
 */
fun withNowTick(ticks: List<AxisTick>, now: AxisTick, minGap: Float): List<AxisTick> =
    (ticks.filter { abs(it.position - now.position) >= minGap } + now).sortedBy { it.position }

/** Ticks for the values of [scale] given by [LinearScale.ticks], labelled by [label]. */
fun valueTicks(scale: LinearScale, target: Int, label: (Double) -> String): List<AxisTick> =
    scale.ticks(target).map { AxisTick(scale.map(it), label(it)) }

/** Time label formats for chart axes. All use 24-hour time in the given locale. */
object AxisLabels {
    /** Two-digit hour: "06". */
    fun hour(locale: Locale): (ZonedDateTime) -> String {
        val format = DateTimeFormatter.ofPattern("HH", locale)
        return { format.format(it) }
    }

    /** Hour and minute: "14:02". */
    fun clock(locale: Locale): (ZonedDateTime) -> String {
        val format = DateTimeFormatter.ofPattern("HH:mm", locale)
        return { format.format(it) }
    }
}

/**
 * Left edge for a label of [labelWidth] centred on [center], held inside a chart of [chartWidth], so
 * that the first and last labels do not clip.
 */
internal fun labelLeft(center: Float, labelWidth: Float, chartWidth: Float): Float =
    (center - labelWidth / 2f).coerceIn(0f, max(0f, chartWidth - labelWidth))

/**
 * Draws the labels of [ticks] along a vertical axis, right-aligned to [right] and centred on each tick.
 */
fun DrawScope.drawYAxisLabels(
    ticks: List<AxisTick>,
    measurer: TextMeasurer,
    style: TextStyle,
    color: Color,
    right: Float,
) {
    for (tick in ticks) {
        if (tick.label.isEmpty()) continue
        val layout = measurer.measure(tick.label, style)
        val height = layout.size.height.toFloat()
        val top = labelLeft(tick.position, height, size.height)
        drawText(layout, color = color, topLeft = Offset(right - layout.size.width, top))
    }
}

/** Dash pattern of chart guide lines, in pixels: on, off. */
private const val GUIDE_DASH_ON = 4f
private const val GUIDE_DASH_OFF = 4f

/** Path effect for dashed guide lines: thresholds, tower-change markers, band edges. */
fun guideDash(density: Float): PathEffect =
    PathEffect.dashPathEffect(floatArrayOf(GUIDE_DASH_ON * density, GUIDE_DASH_OFF * density))

/**
 * Draws a vertical grid line at each tick across the full chart height.
 *
 * Use the `line` colour of the theme. Pass [dash] from [guideDash] for a dashed line.
 */
fun DrawScope.drawVerticalGrid(ticks: List<AxisTick>, color: Color, strokeWidth: Float, dash: PathEffect? = null) {
    for (tick in ticks) {
        drawLine(
            color = color,
            start = Offset(tick.position, 0f),
            end = Offset(tick.position, size.height),
            strokeWidth = strokeWidth,
            pathEffect = dash,
        )
    }
}

/**
 * Draws a horizontal grid line at each tick across the full chart width.
 *
 * Use the `line` colour of the theme. Pass [dash] from [guideDash] for a dashed line.
 */
fun DrawScope.drawHorizontalGrid(ticks: List<AxisTick>, color: Color, strokeWidth: Float, dash: PathEffect? = null) {
    for (tick in ticks) {
        drawLine(
            color = color,
            start = Offset(0f, tick.position),
            end = Offset(size.width, tick.position),
            strokeWidth = strokeWidth,
            pathEffect = dash,
        )
    }
}
