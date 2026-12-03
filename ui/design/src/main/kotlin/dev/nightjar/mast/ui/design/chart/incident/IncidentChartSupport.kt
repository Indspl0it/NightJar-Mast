package dev.nightjar.mast.ui.design.chart.incident

import android.content.res.Resources
import android.text.format.DateFormat
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.AxisTick
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.TimeScale
import dev.nightjar.mast.ui.design.chart.core.coalesceSpans
import dev.nightjar.mast.ui.design.chart.core.timeTicks
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A time window with an exclusive end, in epoch milliseconds. Used for blind spans. */
@Immutable
data class TimeWindow(
    /** First instant, epoch milliseconds. */
    val startMillis: Long,
    /** Instant after the last instant, epoch milliseconds. */
    val endMillis: Long,
) {
    init {
        require(endMillis >= startMillis) { "A time window must not end before it starts" }
    }

    /** True when this window and the window from [start] to [end] share at least one instant. */
    fun overlaps(start: Long, end: Long): Boolean = startMillis < end && start < endMillis
}

/**
 * Text helpers for the summary sentences and the labels of the incident charts.
 *
 * All text comes from the string resources of this module in the current locale. Clock times in
 * [zone] follow the 12-hour or 24-hour setting of the phone and the time pattern of the locale.
 */
internal class ChartText(
    private val resources: Resources,
    /** Locale for numbers and times. */
    val locale: Locale,
    /** Time zone for clock times. */
    val zone: ZoneId,
    /** True when the phone uses 24-hour time. */
    val is24Hour: Boolean,
) {
    private val clockFormat = clockFormatter(locale, is24Hour, withSeconds = false)
    private val secondsFormat = clockFormatter(locale, is24Hour, withSeconds = true)
    private val integerFormat = NumberFormat.getIntegerInstance(locale)
    private val decimalFormat = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 1
    }

    /** Clock time of [millis]: "14:02", or "2:02 PM" with 12-hour time in English. */
    fun clock(millis: Long): String = clockFormat.format(Instant.ofEpochMilli(millis).atZone(zone))

    /** Clock time of [millis] with seconds: "14:02:05", or "2:02:05 PM" with 12-hour time in English. */
    fun clockSeconds(millis: Long): String = secondsFormat.format(Instant.ofEpochMilli(millis).atZone(zone))

    /** A whole number in the locale: "1,440". */
    fun number(value: Int): String = integerFormat.format(value.toLong())

    /** A number with at most one decimal in the locale: "2.5", "3". */
    fun number(value: Double): String = decimalFormat.format(value)

    /** The string [id] with [args]. */
    fun string(@StringRes id: Int, vararg args: Any): String = resources.getString(id, *args)

    /** The plural string [id] for [count] with [args]. */
    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        resources.getQuantityString(id, count, *args)

    /** Label of a network type: "5G". These are technical names. */
    fun network(type: ChartNetworkType): String = string(
        when (type) {
            ChartNetworkType.FiveG -> R.string.design_kit_net_5g
            ChartNetworkType.FourG -> R.string.design_kit_net_4g
            ChartNetworkType.ThreeG -> R.string.design_kit_net_3g
            ChartNetworkType.TwoG -> R.string.design_kit_net_2g
        },
    )

    /** "Unknown on this phone", the legend label of every unknown span. */
    fun unknownLegend(): String = string(R.string.design_chart_incident_unknown)

    /** Spoken name of a chart mark level: "Suspicious" or "Threat". */
    fun markLevel(level: ChartMarkLevel): String = string(
        when (level) {
            ChartMarkLevel.Warn -> R.string.glyph_warn
            ChartMarkLevel.Bad -> R.string.glyph_bad
        },
    )

    /**
     * [phrase] as a full sentence: with the end mark of the locale added, unless the phrase already ends
     * with an end mark, for example a label that is a question.
     */
    fun sentence(phrase: String): String {
        val trimmed = phrase.trimEnd()
        return if (trimmed.isNotEmpty() && trimmed.last() in SENTENCE_END_MARKS) {
            trimmed
        } else {
            string(R.string.design_chart_incident_sentence, trimmed)
        }
    }

    /** Joins [items] as a list in a sentence: "A", "A and B", "A, B and C". An empty list gives "". */
    fun join(items: List<String>): String = when (items.size) {
        0 -> ""
        1 -> items[0]
        else -> {
            var head = items[0]
            for (i in 1 until items.lastIndex) head = string(R.string.design_chart_incident_list_more, head, items[i])
            string(R.string.design_chart_incident_list_last, head, items.last())
        }
    }
}

/** Characters that end a sentence: full stop, question mark, exclamation mark and the Devanagari danda. */
private const val SENTENCE_END_MARKS = ".?!\u0964"

/**
 * A clock formatter for [locale]: the best localized pattern for hours and minutes (and seconds when
 * [withSeconds]), in 24-hour or 12-hour form.
 */
internal fun clockFormatter(locale: Locale, is24Hour: Boolean, withSeconds: Boolean): DateTimeFormatter {
    val skeleton = when {
        is24Hour && withSeconds -> "Hms"
        is24Hour -> "Hm"
        withSeconds -> "hms"
        else -> "hm"
    }
    return DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
}

/**
 * [ChartText] for the current configuration, the 12-hour or 24-hour setting and [zone]. A locale
 * change gives a new instance.
 */
@Composable
internal fun rememberChartText(zone: ZoneId): ChartText {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val is24Hour = DateFormat.is24HourFormat(context)
    return remember(configuration, context, zone, is24Hour) {
        val locale = if (configuration.locales.isEmpty) Locale.getDefault() else configuration.locales[0]
        ChartText(context.resources, locale, zone, is24Hour)
    }
}

/**
 * Clips [spans] to the window from [start] to [end], sorts them, joins neighbours with the same state,
 * and fills every gap, also before the first span and after the last span, with an unknown span.
 *
 * The result covers the window exactly. An empty input gives one unknown span over the whole window.
 * Overlapping input spans are cut, so the later span starts where the earlier one ends.
 */
internal fun <T> normalizeSpans(spans: List<ChartSpan<T>>, start: Long, end: Long): List<ChartSpan<T>> {
    require(end >= start) { "The window must not end before it starts" }
    if (end == start) return emptyList()
    val clipped = spans.mapNotNull { span ->
        val s = max(span.startMillis, start)
        val e = min(span.endMillis, end)
        if (e > s) ChartSpan(s, e, span.state) else null
    }
    val joined = coalesceSpans(clipped, maxGapMillis = 0)
    val out = ArrayList<ChartSpan<T>>(joined.size + 2)
    val first = joined.firstOrNull()
    if (first == null) return listOf(ChartSpan(start, end, SpanState.Unknown))
    if (first.startMillis > start) out += ChartSpan<T>(start, first.startMillis, SpanState.Unknown)
    out += joined
    val last = joined.last()
    if (last.endMillis < end) out += ChartSpan<T>(last.endMillis, end, SpanState.Unknown)
    // Join an added unknown span with an unknown neighbour.
    return coalesceSpans(out, maxGapMillis = 0)
}

/** Tick steps the time axes may use, shortest first. The incident ladder starts at 2 minutes. */
private val TickStepsMinutes = longArrayOf(1, 2, 5, 10, 15, 30, 60, 120, 180, 360, 720, 1_440)

/**
 * Time ticks for [scale] with the shortest step from [minStepMinutes] up that leaves at least
 * [minLabelGap] pixels between ticks. A window of zero length gives no ticks.
 */
internal fun adaptiveTimeTicks(
    scale: TimeScale,
    zone: ZoneId,
    minStepMinutes: Long,
    minLabelGap: Float,
    label: (Long) -> String,
): List<AxisTick> {
    val windowMillis = scale.endMillis - scale.startMillis
    if (windowMillis <= 0L) return emptyList()
    val pixels = abs(scale.rangeEnd - scale.rangeStart)
    val step = TickStepsMinutes.firstOrNull { minutes ->
        minutes >= minStepMinutes && pixels * (minutes * MILLIS_PER_MINUTE) / windowMillis >= minLabelGap
    } ?: TickStepsMinutes.last()
    return timeTicks(scale, Duration.ofMinutes(step), zone) { label(it.toInstant().toEpochMilli()) }
}

/**
 * Index of the tick nearest to [focusMillis], when that tick is less than half a tick gap away, or -1.
 * The incident start "14:02" is drawn in bold this way.
 */
internal fun focusTickIndex(ticks: List<AxisTick>, scale: TimeScale, focusMillis: Long?): Int {
    if (focusMillis == null || ticks.isEmpty()) return -1
    if (focusMillis < scale.startMillis || focusMillis > scale.endMillis) return -1
    val focus = scale.map(focusMillis)
    val nearest = ticks.indices.minByOrNull { abs(ticks[it].position - focus) } ?: return -1
    val gap = if (ticks.size > 1) abs(ticks[1].position - ticks[0].position) else Float.MAX_VALUE
    return if (abs(ticks[nearest].position - focus) < gap / 2f) nearest else -1
}

/** True when [span] and the window from [start] to [end] share at least one instant. */
internal fun ChartSpan<*>.overlaps(start: Long, end: Long): Boolean = startMillis < end && start < endMillis

/** Milliseconds in one minute. */
internal const val MILLIS_PER_MINUTE = 60_000L

/** Length of the one-shot draw-in of a chart. Reduced motion turns it off. */
internal const val DRAW_IN_MILLIS = 900

/**
 * Progress of the one-shot draw-in, from 0 to 1. With [animate] false the chart shows its end state at
 * once: for screenshots and for the reduced-motion setting. A new [key] starts the draw-in again.
 */
@Composable
internal fun rememberDrawIn(animate: Boolean, key: Any?): State<Float> {
    val progress = remember(key) { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(key, animate) {
        if (animate) {
            progress.animateTo(1f, tween(DRAW_IN_MILLIS, easing = FastOutSlowInEasing))
        } else {
            progress.snapTo(1f)
        }
    }
    return progress.asState()
}

/**
 * Clips the drawing in [block] to the part of the plot from [plotLeft] to [plotRight] that the
 * draw-in has revealed. The reveal runs from the start side: left to right, or right to left in a
 * right-to-left layout.
 */
internal inline fun DrawScope.revealClip(
    progress: Float,
    plotLeft: Float,
    plotRight: Float,
    rtl: Boolean,
    block: DrawScope.() -> Unit,
) {
    if (progress >= 1f) {
        block()
        return
    }
    val width = (plotRight - plotLeft) * progress.coerceIn(0f, 1f)
    val left = if (rtl) plotRight - width else 0f
    val right = if (rtl) size.width else plotLeft + width
    clipRect(left = left, top = 0f, right = right, bottom = size.height) { block() }
}
