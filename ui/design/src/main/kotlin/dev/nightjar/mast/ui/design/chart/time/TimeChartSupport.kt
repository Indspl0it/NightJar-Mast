package dev.nightjar.mast.ui.design.chart.time

import android.content.res.Resources
import android.text.format.DateFormat
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.HatchSegment
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.TimeScale
import dev.nightjar.mast.ui.design.chart.core.coalesceSpans
import dev.nightjar.mast.ui.design.chart.core.hatchSegments
import dev.nightjar.mast.ui.design.chart.incident.clockFormatter
import dev.nightjar.mast.ui.design.glyph.GlyphGeometry
import dev.nightjar.mast.ui.design.glyph.pathOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.TextStyle as JavaTextStyle
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Length of the one-shot draw-in of a time chart. The kit allows up to 900 ms. */
internal const val DRAW_IN_MILLIS = 700

/** Items a summary list reads by name. Longer lists read the first two and "and n more". */
internal const val MAX_LIST_ITEMS = 2

/** Events, gaps or lanes a summary reads one by one. More read as one count sentence. */
internal const val MAX_SUMMARY_ITEMS = 2

/** Milliseconds in one minute. */
internal const val MINUTE_MILLIS = 60_000L

/** Milliseconds in one hour. */
internal const val HOUR_MILLIS = 3_600_000L

/**
 * Progress of the one-shot draw-in, from 0 to 1. With [animate] false the chart draws its end state
 * at once: for goldens and for the reduced-motion setting. Compose also ends the animation at once
 * when the system animation scale is 0.
 */
@Composable
internal fun rememberDrawIn(animate: Boolean): State<Float> {
    val progress = remember { Animatable(if (animate) 0f else 1f) }
    LaunchedEffect(animate) {
        if (animate) {
            progress.animateTo(1f, tween(DRAW_IN_MILLIS, easing = FastOutSlowInEasing))
        } else {
            progress.snapTo(1f)
        }
    }
    return progress.asState()
}

/**
 * A time x axis between the pixel edges [left] and [right]. In right-to-left layouts time runs from
 * right to left, so the scale maps the window start to [right].
 */
internal fun timeAxis(startMillis: Long, endMillis: Long, left: Float, right: Float, rtl: Boolean): TimeScale =
    if (rtl) TimeScale(startMillis, endMillis, right, left) else TimeScale(startMillis, endMillis, left, right)

/** Rectangle between two x positions in either order, from [top] to [bottom]. */
internal fun spanRect(x1: Float, x2: Float, top: Float, bottom: Float): Rect =
    Rect(min(x1, x2), top, max(x1, x2), bottom)

/**
 * Widens [rect] about its centre to at least [minWidth] and holds it inside [left]..[right], so that a
 * one-minute span stays visible on a 24-hour lane.
 */
internal fun atLeastWide(rect: Rect, minWidth: Float, left: Float, right: Float): Rect {
    if (rect.width >= minWidth) return rect
    val width = min(minWidth, max(0f, right - left))
    val centre = rect.center.x
    val l = (centre - width / 2f).coerceIn(left, max(left, right - width))
    return Rect(l, rect.top, l + width, rect.bottom)
}

/**
 * The pixel rectangles of the not-encrypted [ranges] (epoch milliseconds) inside [startMillis] to
 * [endMillis] on [scale], from [top] to [bottom]. Each is at least [minWidth] wide, so a short span
 * without encryption stays visible.
 */
internal fun notEncryptedRects(
    ranges: List<LongRange>,
    startMillis: Long,
    endMillis: Long,
    scale: TimeScale,
    top: Float,
    bottom: Float,
    minWidth: Float,
    left: Float,
    right: Float,
): List<Rect> = ranges.mapNotNull { range ->
    val a = range.first.coerceIn(startMillis, endMillis)
    val b = range.last.coerceIn(startMillis, endMillis)
    if (b <= a) null else atLeastWide(spanRect(scale.map(a), scale.map(b), top, bottom), minWidth, left, right)
}

/**
 * Draws time without encryption on a filled bar: short cuts in [gapColor] ([dashOn] on, [dashOff]
 * off, like the dashed line of the day ladder), so the bar reads as dashed and keeps its network colour.
 */
internal fun DrawScope.drawNotEncrypted(rect: Rect, gapColor: Color, dashOn: Float, dashOff: Float) {
    if (rect.width <= 0f || dashOn <= 0f || dashOff <= 0f) return
    var x = rect.left + dashOn
    while (x < rect.right) {
        val w = min(dashOff, rect.right - x)
        drawRect(gapColor, Offset(x, rect.top), Size(w, rect.height))
        x += dashOn + dashOff
    }
}

/** Largest pixel position the column merge works with. Positions beyond it are held at it. */
private const val MAX_PIXEL = 1_000_000f

/** One drawn piece of a lane in pixels: from [left] to [right], with one state. */
internal data class PixelSpan<out T>(val left: Float, val right: Float, val state: SpanState<T>)

/**
 * Maps [spans] onto [scale] and merges them per pixel column, so that a lane draws at most one piece
 * per pixel column however many spans the data holds. Pieces come in screen order, left to right.
 *
 * A span that covers whole columns keeps its own piece. A column that holds parts of more than one
 * span becomes one piece: unknown when any unknown time falls in it, else the state with the most
 * time in it (on a tie, the first). Neighbouring pieces with the same state are joined. Gaps wider
 * than a column stay gaps. The loop runs at most once per span plus once per column.
 */
internal fun <T> mergeToPixelColumns(spans: List<ChartSpan<T>>, scale: TimeScale): List<PixelSpan<T>> {
    val ranges = spans.mapNotNull { span ->
        val a = scale.map(span.startMillis)
        val b = scale.map(span.endMillis)
        if (!a.isFinite() || !b.isFinite()) return@mapNotNull null
        // Held to a sane pixel range, so that column numbers stay exact in Float and Int.
        val l = min(a, b).coerceIn(-MAX_PIXEL, MAX_PIXEL)
        val r = max(a, b).coerceIn(-MAX_PIXEL, MAX_PIXEL)
        if (r > l) PixelSpan(l, r, span.state) else null
    }.sortedBy { it.left }
    val out = ArrayList<PixelSpan<T>>()
    fun emit(left: Float, right: Float, state: SpanState<T>) {
        val last = out.lastOrNull()
        if (last != null && last.state == state && last.right >= left) {
            out[out.lastIndex] = last.copy(right = max(last.right, right))
        } else {
            out += PixelSpan(left, right, state)
        }
    }
    var column = Int.MIN_VALUE
    val weights = LinkedHashMap<SpanState<T>, Float>()
    fun flush() {
        if (weights.isEmpty()) return
        val state = if (SpanState.Unknown in weights) {
            SpanState.Unknown
        } else {
            weights.entries.fold(weights.entries.first()) { best, e -> if (e.value > best.value) e else best }.key
        }
        emit(column.toFloat(), column + 1f, state)
        weights.clear()
    }
    for (range in ranges) {
        var x = range.left
        while (x < range.right) {
            val c = floor(x).toInt()
            if (c != column) {
                flush()
                column = c
            }
            val columnEnd = c + 1f
            if (x == c.toFloat() && range.right >= columnEnd && weights.isEmpty()) {
                // Whole columns: one piece up to the last column the span fills.
                val full = floor(range.right)
                emit(x, full, range.state)
                x = full
                column = full.toInt()
            } else {
                val end = min(range.right, columnEnd)
                weights[range.state] = (weights[range.state] ?: 0f) + (end - x)
                x = end
            }
        }
    }
    flush()
    return out
}

/**
 * Pixel ranges of the known spans whose value passes [keep], each at least [minWidth] wide inside
 * [left]..[right], with overlapping ranges of the same value joined. A chart draws them on top of
 * its merged lane, so that a short drop to an older network type stays visible in a busy column.
 * The result holds at most one range per [minWidth] of width for each value.
 */
internal fun <T> widenedRuns(
    spans: List<ChartSpan<T>>,
    scale: TimeScale,
    minWidth: Float,
    left: Float,
    right: Float,
    keep: (T) -> Boolean,
): List<PixelSpan<T>> {
    val byState = LinkedHashMap<SpanState<T>, MutableList<PixelSpan<T>>>()
    for (span in spans) {
        val state = span.state as? SpanState.Known ?: continue
        if (!keep(state.value)) continue
        val a = scale.map(span.startMillis)
        val b = scale.map(span.endMillis)
        if (!a.isFinite() || !b.isFinite() || a == b) continue
        val rect = atLeastWide(spanRect(a, b, 0f, 0f), minWidth, left, right)
        byState.getOrPut(state) { ArrayList() } += PixelSpan(rect.left, rect.right, state)
    }
    val out = ArrayList<PixelSpan<T>>()
    for (runs in byState.values) {
        var current: PixelSpan<T>? = null
        for (run in runs.sortedBy { it.left }) {
            val c = current
            current = when {
                c == null -> run
                run.left <= c.right -> c.copy(right = max(c.right, run.right))
                else -> {
                    out += c
                    run
                }
            }
        }
        current?.let { out += it }
    }
    return out
}

/**
 * Clips [spans] to the window [startMillis]..[endMillis] and fills every part of the window that no
 * span covers with an [SpanState.Unknown] span. Overlaps are cut, neighbours with the same state are
 * joined, and the result covers the window without gaps. An empty window gives an empty list.
 */
internal fun <T> fitToWindow(spans: List<ChartSpan<T>>, startMillis: Long, endMillis: Long): List<ChartSpan<T>> {
    require(endMillis >= startMillis) { "Window must not end before it starts" }
    if (endMillis == startMillis) return emptyList()
    val clipped = spans.mapNotNull { span ->
        val from = max(span.startMillis, startMillis)
        val to = min(span.endMillis, endMillis)
        if (to > from) ChartSpan(from, to, span.state) else null
    }
    if (clipped.isEmpty()) return listOf(ChartSpan(startMillis, endMillis, SpanState.Unknown))
    val joined = coalesceSpans(clipped, maxGapMillis = 0)
    val out = ArrayList<ChartSpan<T>>(joined.size + 2)
    val first = joined.first()
    val last = joined.last()
    if (first.startMillis > startMillis) out += ChartSpan(startMillis, first.startMillis, SpanState.Unknown)
    out += joined
    if (last.endMillis < endMillis) out += ChartSpan(last.endMillis, endMillis, SpanState.Unknown)
    return joinTouching(out)
}

/**
 * Clips [spans] to the window [startMillis]..[endMillis], sorted by start, with overlaps cut so the
 * later span starts where the earlier one ends, and touching neighbours with the same state joined.
 * Unlike [fitToWindow], gaps stay gaps.
 */
internal fun <T> clipSpans(spans: List<ChartSpan<T>>, startMillis: Long, endMillis: Long): List<ChartSpan<T>> {
    val out = ArrayList<ChartSpan<T>>(spans.size)
    for (raw in spans.sortedBy { it.startMillis }) {
        val last = out.lastOrNull()
        var from = max(raw.startMillis, startMillis)
        if (last != null && from < last.endMillis) from = last.endMillis
        val to = min(raw.endMillis, endMillis)
        if (to <= from) continue
        if (last != null && last.state == raw.state && last.endMillis == from) {
            out[out.lastIndex] = last.copy(endMillis = to)
        } else {
            out += ChartSpan(from, to, raw.state)
        }
    }
    return out
}

/** Joins neighbours that touch and have the same state. Input is in time order. */
private fun <T> joinTouching(spans: List<ChartSpan<T>>): List<ChartSpan<T>> {
    val out = ArrayList<ChartSpan<T>>(spans.size)
    for (span in spans) {
        val prev = out.lastOrNull()
        if (prev != null && prev.state == span.state && prev.endMillis == span.startMillis) {
            out[out.lastIndex] = prev.copy(endMillis = span.endMillis)
        } else {
            out += span
        }
    }
    return out
}

/**
 * The network type with the most time in [spans], or null when no span has a known type. On a tie
 * the newer network type wins.
 */
internal fun dominantNetworkType(spans: Iterable<ChartSpan<ChartNetworkType>>): ChartNetworkType? {
    val totals = LongArray(ChartNetworkType.entries.size)
    for (span in spans) {
        val state = span.state as? SpanState.Known ?: continue
        val index = state.value.ordinal
        totals[index] = saturatingAdd(totals[index], span.endMillis - span.startMillis)
    }
    var best = -1
    for (i in totals.indices) {
        if (totals[i] > 0 && (best < 0 || totals[i] > totals[best])) best = i
    }
    return if (best < 0) null else ChartNetworkType.entries[best]
}

/** True for network types older than 4G: 3G and 2G. Summaries name the time spent on them. */
internal fun ChartNetworkType.isOlder(): Boolean = this == ChartNetworkType.ThreeG || this == ChartNetworkType.TwoG

/** [a] + [b], held at [Long.MAX_VALUE] instead of overflowing. Both are not negative. */
internal fun saturatingAdd(a: Long, b: Long): Long {
    val sum = a + b
    return if (sum < 0) Long.MAX_VALUE else sum
}

/** Start of [date] in [zone], epoch milliseconds. A day with a daylight saving change keeps its true length. */
internal fun dayStartMillis(date: LocalDate, zone: ZoneId): Long = date.atStartOfDay(zone).toInstant().toEpochMilli()

/** End of [date] in [zone]: the start of the next day, epoch milliseconds. */
internal fun dayEndMillis(date: LocalDate, zone: ZoneId): Long = dayStartMillis(date.plusDays(1), zone)

/** Date and time skeletons. The locale picks the field order, separators and digits. */
internal const val HOUR_24_SKELETON = "HH"
internal const val HOUR_12_SKELETON = "ha"
internal const val WEEKDAY_DAY_SKELETON = "EEEd"
internal const val DAY_MONTH_SKELETON = "dMMM"
internal const val WEEKDAY_DAY_MONTH_SKELETON = "EEEdMMM"

/**
 * A formatter for the best pattern of [skeleton] in [locale], with the digits of [locale]. For example
 * "EEEdMMM" gives "Sat 21 Nov" in English (India) and "Sat, Nov 21" in English (United States).
 */
internal fun localeFormatter(locale: Locale, skeleton: String): DateTimeFormatter =
    DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
        .withDecimalStyle(DecimalStyle.of(locale))

/**
 * Formats summary and label text for the time charts in one locale. Every word comes from the string
 * resources of this module, so summaries follow the current locale.
 */
internal class TimeChartText(
    private val res: Resources,
    val locale: Locale,
    /** True when the phone uses 24-hour time. Summary times then read "14:02", else "2:02 PM". */
    val is24Hour: Boolean = true,
) {
    private val clockFormat = clockFormatter(locale, is24Hour, withSeconds = false)
        .withDecimalStyle(DecimalStyle.of(locale))
    private val hourFormat = localeFormatter(locale, if (is24Hour) HOUR_24_SKELETON else HOUR_12_SKELETON)
    private val dayFormat = localeFormatter(locale, WEEKDAY_DAY_SKELETON)
    private val dayMonthFormat = localeFormatter(locale, DAY_MONTH_SKELETON)
    private val weekdayDateFormat = localeFormatter(locale, WEEKDAY_DAY_MONTH_SKELETON)

    /**
     * A string resource with format arguments. Without arguments the string is not formatted, so a
     * literal "%" in a string marked formatted="false" (for example "<1%") stays as written.
     */
    fun get(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) res.getString(id) else res.getString(id, *args)

    /** A plural resource for [count], with [count] as the first argument. */
    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        res.getQuantityString(id, count, count, *args)

    /** Clock time of [epochMillis] in [zone]: "14:02", or "2:02 PM" with 12-hour time. */
    fun clock(epochMillis: Long, zone: ZoneId): String = clockFormat.format(
        Instant.ofEpochMilli(epochMillis).atZone(zone),
    )

    /** Clock time of a tick on a time axis, in the phone's 12-hour or 24-hour form. */
    fun clock(time: ZonedDateTime): String = clockFormat.format(time)

    /** Hour of a tick on a day axis: "06", or "6 AM" with 12-hour time. */
    fun hour(time: ZonedDateTime): String = hourFormat.format(time)

    /** Short weekday and day of month: "Sun 8". */
    fun weekdayAndDay(date: LocalDate): String = dayFormat.format(date)

    /** Short weekday, day and month: "Sat 21 Nov". */
    fun weekdayDate(date: LocalDate): String = weekdayDateFormat.format(date)

    /** Day and short month: "8 Nov". */
    fun dayAndMonth(date: LocalDate): String = dayMonthFormat.format(date)

    /** Full weekday name: "Friday". */
    fun weekdayLong(date: LocalDate): String = date.dayOfWeek.getDisplayName(JavaTextStyle.FULL, locale)

    /** Short weekday name: "Fri". */
    fun weekdayShort(date: LocalDate): String = date.dayOfWeek.getDisplayName(JavaTextStyle.SHORT, locale)

    /** One-letter weekday: "F". */
    fun weekdayInitial(date: LocalDate): String = date.dayOfWeek.getDisplayName(JavaTextStyle.NARROW, locale)

    /** Display label of a network type: "5G". */
    fun network(type: ChartNetworkType): String = res.getString(networkLabelRes(type))

    /** Spoken name of a chart mark level: "Threat". */
    fun level(level: ChartMarkLevel): String = res.getString(
        when (level) {
            ChartMarkLevel.Warn -> R.string.glyph_warn
            ChartMarkLevel.Bad -> R.string.glyph_bad
        },
    )

    /**
     * "A" or "A and B". A longer list reads the first [MAX_LIST_ITEMS] items and the count of the
     * rest: "A, B and 3 more". An empty list gives an empty string.
     */
    fun list(items: List<String>): String = list(items) { it }

    /**
     * [list] of [items], labelled by [label]. Only the items the text reads are labelled, so a list
     * of 1,440 spans costs two labels.
     */
    fun <T> list(items: List<T>, label: (T) -> String): String {
        if (items.isEmpty()) return ""
        if (items.size == 1) return label(items[0])
        if (items.size <= MAX_LIST_ITEMS) {
            return get(R.string.design_chart_time_list_pair, label(items[0]), label(items[1]))
        }
        var head = label(items[0])
        for (i in 1 until MAX_LIST_ITEMS) head = get(R.string.design_chart_time_list_item, head, label(items[i]))
        val rest = plural(R.plurals.design_chart_time_list_more, items.size - MAX_LIST_ITEMS)
        return get(R.string.design_chart_time_list_pair, head, rest)
    }

    /**
     * A duration in words: "less than 1 minute", "5 minutes", "2 hours", "2 hours 5 minutes".
     * A negative duration counts as zero.
     */
    fun duration(millis: Long): String {
        val minutes = max(0L, millis) / MINUTE_MILLIS
        if (minutes == 0L) return get(R.string.design_chart_time_duration_under_minute)
        val hours = minutes / 60
        val rest = (minutes % 60).toInt()
        if (hours == 0L) return plural(R.plurals.design_chart_time_minutes, rest)
        val hourText = plural(R.plurals.design_chart_time_hours, hours.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (rest == 0) return hourText
        return get(
            R.string.design_chart_time_hours_minutes,
            hourText,
            plural(R.plurals.design_chart_time_minutes, rest),
        )
    }

    /** A short duration for a small tile: "<1m", "4m", "2h", "2h 5m". */
    fun shortDuration(millis: Long): String {
        val minutes = max(0L, millis) / MINUTE_MILLIS
        if (minutes == 0L) return get(R.string.design_chart_time_short_under_minute)
        val hours = minutes / 60
        val rest = minutes % 60
        return when {
            hours == 0L -> get(R.string.design_chart_time_short_minutes, rest)
            rest == 0L -> get(R.string.design_chart_time_short_hours, hours)
            else -> get(R.string.design_chart_time_short_hours_minutes, hours, rest)
        }
    }

    /** Sentences joined with one space. Blank sentences are left out. */
    fun sentences(parts: List<String>): String = parts.filter { it.isNotBlank() }.joinToString(" ")

    /**
     * The first [MAX_SUMMARY_ITEMS] of [items], then one sentence with the count of the rest
     * ("3 more items."), so a summary stays short on a busy day.
     */
    fun bounded(items: List<String>): List<String> = bounded(items) { it }

    /** [bounded] for [items] that [sentence] turns into text. Only the sentences read are built. */
    fun <T> bounded(items: List<T>, sentence: (T) -> String): List<String> =
        if (items.size <= MAX_SUMMARY_ITEMS) {
            items.map(sentence)
        } else {
            items.take(MAX_SUMMARY_ITEMS).map(sentence) +
                plural(R.plurals.design_chart_time_more_items, items.size - MAX_SUMMARY_ITEMS)
        }

    /**
     * [bounded] for events, which must never hide the most severe ones: when [items] are too many, the
     * summary reads the [MAX_SUMMARY_ITEMS] most severe ([level], then the earliest), in their
     * original order, then the count of the rest.
     */
    fun <T> boundedBySeverity(items: List<T>, level: (T) -> ChartMarkLevel?, sentence: (T) -> String): List<String> {
        if (items.size <= MAX_SUMMARY_ITEMS) return items.map(sentence)
        val kept = items.indices
            .sortedWith(compareBy({ severityRank(level(items[it])) }, { it }))
            .take(MAX_SUMMARY_ITEMS)
            .sorted()
        return kept.map { sentence(items[it]) } +
            plural(R.plurals.design_chart_time_more_items, items.size - MAX_SUMMARY_ITEMS)
    }
}

/** Sort rank of an event level: Threat first, then Suspicious, then neutral events. */
private fun severityRank(level: ChartMarkLevel?): Int = when (level) {
    ChartMarkLevel.Bad -> 0
    ChartMarkLevel.Warn -> 1
    null -> 2
}

/** Resource of the display label of [type]. The labels are the kit network chip labels. */
@StringRes
internal fun networkLabelRes(type: ChartNetworkType): Int = when (type) {
    ChartNetworkType.FiveG -> R.string.design_kit_net_5g
    ChartNetworkType.FourG -> R.string.design_kit_net_4g
    ChartNetworkType.ThreeG -> R.string.design_kit_net_3g
    ChartNetworkType.TwoG -> R.string.design_kit_net_2g
}

/**
 * [TimeChartText] for the current resources, locale and 12-hour or 24-hour setting. Axis labels and
 * summary sentences both follow the phone setting and the locale digits.
 */
@Composable
internal fun rememberTimeChartText(): TimeChartText {
    val configuration = LocalConfiguration.current
    val context = LocalContext.current
    val res = context.resources
    val locale = configuration.locales.get(0) ?: Locale.ROOT
    val is24Hour = DateFormat.is24HourFormat(context)
    return remember(res, locale, configuration, is24Hour) { TimeChartText(res, locale, is24Hour) }
}

/** Design verdict glyph outline of the Worth-a-look triangle, on the 24 unit viewBox. */
private const val WARN_PATH =
    "M12 2.6c.6 0 1.1.3 1.4.8l8.7 15.3c.6 1.1-.2 2.4-1.4 2.4H3.3c-1.2 0-2-1.3-1.4-2.4L10.6 3.4c.3-.5.8-.8 1.4-.8z"

/**
 * Paths of the verdict glyph shapes, built once per chart. Charts draw glyphs inside their own canvas
 * so that one chart is one drawing.
 */
internal class MarkGlyphPaths {
    /** Rounded triangle of Suspicious. */
    val warn: Path = PathParser().parsePathString(WARN_PATH).toPath()

    /** 12 point burst of Threat. */
    val burst: Path = pathOf(
        GlyphGeometry.burst(12f, 12f, GlyphGeometry.GLYPH_BURST_OUTER, GlyphGeometry.GLYPH_BURST_INNER),
    )
}

/** A blind spot rectangle with its hatch lines, built in a draw cache by [blindSpot]. */
internal class BlindSpotGeometry(val rect: Rect, val hatch: List<HatchSegment>)

/** [rect] as a blind spot with its dense hatch lines. Compute it in a draw cache. */
internal fun Density.blindSpot(rect: Rect): BlindSpotGeometry {
    val empty = rect.width <= 0f || rect.height <= 0f
    return BlindSpotGeometry(rect, if (empty) emptyList() else hatchSegments(rect, BLIND_HATCH_DP * density))
}

/** Hatch spacing of a blind spot in dp. */
private const val BLIND_HATCH_DP = 3f
