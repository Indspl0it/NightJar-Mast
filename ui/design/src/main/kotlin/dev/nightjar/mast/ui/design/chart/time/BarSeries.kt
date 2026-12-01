package dev.nightjar.mast.ui.design.chart.time

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.IncidentMarkSize
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.LocalDate
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** One bar of a bar series. */
@Immutable
data class BarSpec(
    /** Bar height as a share of the fixed scale, 0 to 1. Null: no data, the slot draws hatched. */
    val value: Float?,
    /** Share of the bar, 0 to 1, that NightJar did not watch. It draws as a hatched cap on top of the bar. */
    val unseen: Float = 0f,
    /** Incident of this bar. A dot (threat) or a ring (suspicious) sits above it. */
    val mark: ChartMarkLevel? = null,
)

/** One bar in pixels. */
@Immutable
data class BarGeometry(
    val slot: Rect,
    /** The part that was watched. */
    val fill: Rect?,
    /** The thin stub of a zero value. */
    val stub: Rect?,
    /** The unseen cap, or the whole slot for a bar with no data. */
    val hatch: Rect?,
    val markAt: Offset?,
)

/**
 * Lays out [bars] in one row of [width] by [height] pixels: equal slots with [gap] between them. A bar
 * with a value above 0 is at least [minFill] tall. A value of 0 is a stub of [stubHeight]. An unseen
 * cap is at least [minHatch] tall and sits on top of the watched part. The incident mark sits
 * [markRadius] above the top of its bar, held inside the chart.
 */
fun barSeriesGeometry(
    bars: List<BarSpec>,
    width: Float,
    height: Float,
    gap: Float,
    minFill: Float,
    markRadius: Float,
    rtl: Boolean = false,
    stubHeight: Float = minFill / 2f,
    minHatch: Float = 0f,
): List<BarGeometry> {
    val n = bars.size
    if (n == 0 || width <= 0f || height <= 0f) return emptyList()
    val slotW = ((width - gap * (n - 1)) / n).coerceAtLeast(0.5f)
    return bars.mapIndexed { i, bar ->
        val slotIndex = if (rtl) n - 1 - i else i
        val left = slotIndex * (slotW + gap)
        val slot = Rect(left, 0f, left + slotW, height)
        val value = bar.value ?: return@mapIndexed BarGeometry(slot, null, null, slot, null)
        val v = value.coerceIn(0f, 1f)
        if (v <= 0f) {
            val stub = Rect(left, height - stubHeight, left + slotW, height)
            return@mapIndexed BarGeometry(slot, null, stub, null, bar.mark?.let { Offset(left + slotW / 2f, height - stubHeight - markRadius) })
        }
        val total = max(minFill, v * height)
        val top = height - total
        val unseen = bar.unseen.coerceIn(0f, 1f)
        val hatchH = if (unseen > 0f) max(minHatch, total * unseen).coerceAtMost(total) else 0f
        val hatch = if (hatchH > 0f) Rect(left, top, left + slotW, top + hatchH) else null
        val fill = if (total - hatchH > 0f) Rect(left, top + hatchH, left + slotW, height) else null
        val mark = bar.mark?.let { Offset(left + slotW / 2f, max(markRadius, top - markRadius)) }
        BarGeometry(slot, fill, null, hatch, mark)
    }
}

/** Look of a bar series. All sizes are in dp. */
@Immutable
class BarStyle(
    val gap: Dp,
    val corner: Dp,
    val minFill: Dp,
    val stubHeight: Dp,
    val stubCorner: Dp = corner,
    /** Opacity of every bar but the last one. */
    val olderAlpha: Float = 1f,
    val minHatch: Dp = 0.dp,
)

private val MARK_ROOM = 6.dp
private val LABEL_GAP = 4.dp

/** A label under one bar: a short text, whether it is the emphasised one (today, the latest day), and whether it is mono. */
@Immutable
data class BarLabel(val text: String, val emphasised: Boolean = false, val mono: Boolean = false)

@Composable
private fun BarSeriesCanvas(
    bars: List<BarSpec>,
    labels: List<List<BarLabel>>,
    barHeight: Dp,
    style: BarStyle,
    fillColour: (Int) -> Color,
    stubColour: Color,
    summary: String,
    modifier: Modifier,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val marks = rememberIncidentMarkColors(bars.map { it.mark }, colors.bg)
    val lineH = remember(measurer, type) { measurer.measure("00", type.chartAxis).size.height }
    val total = with(density) { barHeight + (lineH.toDp() + LABEL_GAP) * labels.size }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(total)
            .chartSummary(summary)
            .drawWithCache {
                val geometry = barSeriesGeometry(
                    bars, size.width, barHeight.toPx(), style.gap.toPx(), style.minFill.toPx(),
                    MARK_ROOM.toPx(), rtl, style.stubHeight.toPx(), style.minHatch.toPx(),
                )
                val laid = labels.map { row ->
                    row.map { l ->
                        val base = if (l.mono) type.mono.copy(fontSize = 10.sp, lineHeight = 12.sp) else type.chartAxis
                        measurer.measure(
                            l.text,
                            base.copy(
                                color = if (l.emphasised) colors.text1 else colors.text3,
                                fontWeight = if (l.emphasised) FontWeight.SemiBold else null,
                            ),
                        )
                    }
                }
                val corner = CornerRadius(style.corner.toPx())
                val stubCorner = CornerRadius(style.stubCorner.toPx())
                onDrawBehind {
                    for ((i, g) in geometry.withIndex()) {
                        val alpha = if (i == geometry.lastIndex) 1f else style.olderAlpha
                        g.hatch?.let {
                            drawRoundRect(colors.surface2, it.topLeft, Size(it.width, it.height), corner)
                            drawUnknownSpan(it, colors.text4)
                        }
                        g.fill?.let { drawRoundRect(fillColour(i).copy(alpha = alpha), it.topLeft, Size(it.width, it.height), corner) }
                        g.stub?.let { drawRoundRect(stubColour, it.topLeft, Size(it.width, it.height), stubCorner) }
                    }
                    for ((i, g) in geometry.withIndex()) {
                        val at = g.markAt ?: continue
                        val level = bars[i].mark ?: continue
                        drawIncidentMark(at, level, marks, IncidentMarkSize.Ladder)
                    }
                    laid.forEachIndexed { row, items ->
                        val y = barHeight.toPx() + (LABEL_GAP.toPx() + lineH) * row + LABEL_GAP.toPx()
                        placeLabels(items, geometry, size.width, y)
                    }
                }
            },
    )
}

private fun DrawScope.placeLabels(items: List<TextLayoutResult>, geometry: List<BarGeometry>, width: Float, y: Float) {
    if (items.size == geometry.size) {
        items.forEachIndexed { i, layout ->
            val slot = geometry[i].slot
            val x = (slot.center.x - layout.size.width / 2f).coerceIn(0f, max(0f, width - layout.size.width))
            drawText(layout, topLeft = Offset(x, y))
        }
    } else {
        // Fewer labels: the first at the start edge, the last at the end edge, the others spread between.
        val last = items.lastIndex
        items.forEachIndexed { i, layout ->
            val frac = if (last == 0) 0f else i.toFloat() / last
            val x = (frac * (width - layout.size.width)).coerceIn(0f, max(0f, width - layout.size.width))
            drawText(layout, topLeft = Offset(x, y))
        }
    }
}

/** Number of days of the use strip. */
const val USE_STRIP_DAYS: Int = 14

/** One day of the [UseStrip]. */
@Immutable
data class UseDay(
    val date: LocalDate,
    /** Time the phone used the cell on this day, in milliseconds, or null when there is no data. */
    val usedMillis: Long?,
    /** Network type of the cell, for the bar colour. Null: the primary colour. */
    val network: ChartNetworkType? = null,
) {
    init {
        require(usedMillis == null || usedMillis >= 0L) { "Use time must not be negative" }
    }
}

/** Data of [UseStrip]. */
@Immutable
data class UseStripData(
    /** The last day. The strip shows [USE_STRIP_DAYS] days ending on it. */
    val lastDay: LocalDate,
    /** Days in any order. A day that is not listed has no data. The last entry for a date wins. */
    val days: List<UseDay>,
)

/** Exactly [USE_STRIP_DAYS] days, oldest first, ending on [UseStripData.lastDay]. */
fun useStripDays(data: UseStripData): List<UseDay> {
    val first = data.lastDay.minusDays((USE_STRIP_DAYS - 1).toLong())
    val byDate = HashMap<LocalDate, UseDay>()
    for (d in data.days) if (!d.date.isBefore(first) && !d.date.isAfter(data.lastDay)) byDate[d.date] = d
    return List(USE_STRIP_DAYS) { i ->
        val date = first.plusDays(i.toLong())
        byDate[date] ?: UseDay(date, null)
    }
}

private const val DAY_MILLIS_SCALE = 24L * 60L * 60L * 1000L

/** Bar height share of [usedMillis] on the fixed scale of 0 to 24 hours. */
fun useShare(usedMillis: Long): Float = (usedMillis.toDouble() / DAY_MILLIS_SCALE).toFloat().coerceIn(0f, 1f)

private val USE_STYLE = BarStyle(gap = 5.dp, corner = 3.dp, minFill = 2.dp, stubHeight = 2.dp, olderAlpha = 0.8f)

/**
 * Use of one cell over the last 14 days, as in the Cell screen: one bar per day on the fixed scale of 0
 * to 24 hours (older days at 80 % opacity, the last day full), a thin stub for a day of no use, the
 * weekday initial under each bar (the last day emphasised) and the first and last date under that. A
 * day with no data is hatched.
 */
@Composable
fun UseStrip(data: UseStripData, modifier: Modifier = Modifier, height: Dp = 56.dp) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val days = remember(data) { useStripDays(data) }
    val bars = remember(days) { days.map { BarSpec(it.usedMillis?.let(::useShare)) } }
    val labels = remember(days, text) {
        listOf(
            days.mapIndexed { i, d -> BarLabel(text.weekdayInitial(d.date), emphasised = i == days.lastIndex) },
            listOf(BarLabel(text.dayAndMonth(days.first().date)), BarLabel(text.dayAndMonth(days.last().date))),
        )
    }
    val summary = remember(days, text) { useSummary(days, text) }
    BarSeriesCanvas(
        bars = bars,
        labels = labels,
        barHeight = height,
        style = USE_STYLE,
        fillColour = { i -> days[i].network?.let { colors.networkRampColor(it) } ?: colors.primary },
        stubColour = colors.surface4,
        summary = summary,
        modifier = modifier,
    )
}

private fun useSummary(days: List<UseDay>, text: TimeChartText): String {
    val known = days.filter { it.usedMillis != null }
    if (known.isEmpty()) return text.get(R.string.design_chart_kit_use_none)
    val total = known.sumOf { it.usedMillis ?: 0L }
    val busiest = known.maxByOrNull { it.usedMillis ?: 0L }!!
    return text.get(R.string.design_chart_kit_use_summary, known.size, text.duration(total), text.weekdayDate(busiest.date))
}

/** Number of days of the coverage bars. */
const val COVERAGE_BAR_DAYS: Int = 7

/** One day of [CoverageBars]. */
@Immutable
data class CoverageBarDay(
    val date: LocalDate,
    /** Share of the day that NightJar watched, 0 to 1, or null when the day has no record. */
    val seenShare: Float?,
) {
    init {
        require(seenShare == null || seenShare in 0f..1f) { "A share is between 0 and 1" }
    }
}

/** Data of [CoverageBars]. */
@Immutable
data class CoverageBarsData(
    /** The last day, today. */
    val lastDay: LocalDate,
    /** Days in any order. A day that is not listed has no record. */
    val days: List<CoverageBarDay>,
)

/** Exactly [COVERAGE_BAR_DAYS] days, oldest first. */
fun coverageBarDays(data: CoverageBarsData): List<CoverageBarDay> {
    val first = data.lastDay.minusDays((COVERAGE_BAR_DAYS - 1).toLong())
    val byDate = HashMap<LocalDate, CoverageBarDay>()
    for (d in data.days) if (!d.date.isBefore(first) && !d.date.isAfter(data.lastDay)) byDate[d.date] = d
    return List(COVERAGE_BAR_DAYS) { i ->
        val date = first.plusDays(i.toLong())
        byDate[date] ?: CoverageBarDay(date, null)
    }
}

/** Whole percent of [share]. Only a full share reads 100, so a small gap never rounds up to it. */
fun coveragePercent(share: Float): Int {
    val p = share * 100f
    return if (p >= 100f) 100 else p.roundToInt().coerceIn(0, 99)
}

private val COVERAGE_STYLE = BarStyle(gap = 12.dp, corner = 3.dp, minFill = 2.dp, stubHeight = 2.dp, olderAlpha = 0.7f, minHatch = 3.dp)

/**
 * Seen share of the last 7 days, as in the Monitoring screen: seven bars of full height, no track. The
 * part that NightJar watched is solid (older days at 70 %, today full) and the part it did not watch is a
 * hatched cap on top, at least 3 dp. Under each bar are the weekday (today emphasised) and the whole
 * percent in mono, without a percent sign. A day with no record is hatched through.
 */
@Composable
fun CoverageBars(data: CoverageBarsData, modifier: Modifier = Modifier, height: Dp = 64.dp) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val days = remember(data) { coverageBarDays(data) }
    val bars = remember(days) { days.map { d -> d.seenShare?.let { BarSpec(1f, unseen = 1f - it) } ?: BarSpec(null) } }
    val labels = remember(days, text) {
        listOf(
            days.mapIndexed { i, d -> BarLabel(text.weekdayShort(d.date), emphasised = i == days.lastIndex) },
            days.map { d -> BarLabel(d.seenShare?.let { coveragePercent(it).toString() } ?: "", mono = true) },
        )
    }
    val summary = remember(days, text) {
        val known = days.mapNotNull { it.seenShare }
        if (known.isEmpty()) {
            text.get(R.string.design_chart_kit_coverage_none)
        } else {
            text.get(R.string.design_chart_kit_coverage_summary, coveragePercent(known.average().toFloat()))
        }
    }
    BarSeriesCanvas(
        bars = bars,
        labels = labels,
        barHeight = height,
        style = COVERAGE_STYLE,
        fillColour = { colors.text2 },
        stubColour = colors.surface3,
        summary = summary,
        modifier = modifier,
    )
}

/** Look of [CountBars]. */
enum class CountBarsLook {
    /** Thin bars with a 2 dp gap for a short series, such as the cost of the last days. Zero is a 1 dp line. */
    Compact,

    /** Wide bars with a 3 dp gap for a count per day. Zero is a 3 dp stub. */
    PerDay,
}

/** Data of [CountBars]. */
@Immutable
data class CountBarsData(
    /** One count per bar, oldest first. A negative count is not allowed. */
    val counts: List<Int>,
    /** Indexes of the marked bars. They draw in the chart mark colour (one chart per screen carries marks). */
    val marked: Set<Int> = emptySet(),
    /** Labels under the first, the middle and the last bar, for example dates. Empty for none. */
    val axisLabels: List<String> = emptyList(),
) {
    init {
        require(counts.all { it >= 0 }) { "A count must not be negative" }
    }
}

/** The scale top of [CountBars]: the largest count, and at least 1. */
fun countBarsScaleMax(data: CountBarsData): Int = max(1, data.counts.maxOrNull() ?: 0)

private val COUNT_COMPACT = BarStyle(gap = 2.dp, corner = 1.5.dp, minFill = 2.dp, stubHeight = 1.dp)
private val COUNT_PER_DAY = BarStyle(gap = 3.dp, corner = 3.dp, minFill = 2.dp, stubHeight = 3.dp, stubCorner = 1.5.dp)

/**
 * A count per bar on a scale from 0 to the largest count. [CountBarsLook.Compact] is the thin bar series of
 * the Monitoring and Research screens, [CountBarsLook.PerDay] the "Blocked per day" bars. A marked bar
 * draws in the chart mark colour. Up to three labels sit under the first, the middle and the last bar.
 */
@Composable
fun CountBars(
    data: CountBarsData,
    modifier: Modifier = Modifier,
    look: CountBarsLook = CountBarsLook.Compact,
    height: Dp = 48.dp,
) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val top = remember(data) { countBarsScaleMax(data) }
    val marks = rememberIncidentMarkColors(data.counts.indices.map { if (it in data.marked) ChartMarkLevel.Bad else null })
    val bars = remember(data) { data.counts.map { BarSpec(it.toFloat() / top) } }
    val labels = remember(data) { if (data.axisLabels.isEmpty()) emptyList() else listOf(data.axisLabels.map { BarLabel(it) }) }
    val summary = remember(data, text) {
        text.get(R.string.design_chart_kit_counts_summary, data.counts.sum(), data.counts.size)
    }
    BarSeriesCanvas(
        bars = bars,
        labels = labels,
        barHeight = height,
        style = if (look == CountBarsLook.Compact) COUNT_COMPACT else COUNT_PER_DAY,
        fillColour = { i -> if (i in data.marked) marks.mark else if (look == CountBarsLook.Compact) colors.text3 else colors.text2 },
        stubColour = colors.surface3,
        summary = summary,
        modifier = modifier,
    )
}

/** Hours of one rate bin. */
const val RATE_BIN_HOURS: Int = 3

/** Bins per day. */
const val RATE_BINS_PER_DAY: Int = 24 / RATE_BIN_HOURS

/** Data of [RateBins]. */
@Immutable
data class RateBinsData(
    /** One short label per day, oldest first, for example "Tue". */
    val dayLabels: List<String>,
    /** Event count per 3 hour bin, [RATE_BINS_PER_DAY] bins per day, oldest first. Null: no data. */
    val counts: List<Int?>,
    /** The usual range of one bin, low to high. It draws as a band. */
    val usualLow: Int,
    val usualHigh: Int,
    /** Incident level per bin (same length as [counts]) or null. A ring sits above the bar. */
    val incidents: List<ChartMarkLevel?> = emptyList(),
) {
    init {
        require(counts.size == dayLabels.size * RATE_BINS_PER_DAY) { "Every day has $RATE_BINS_PER_DAY bins" }
        require(usualLow in 0..usualHigh) { "The usual range runs from low to high" }
        require(counts.all { it == null || it >= 0 }) { "A count must not be negative" }
    }
}

/** Scale top of [RateBins]: the largest count or the usual high, and at least 1. */
fun rateBinsScaleMax(data: RateBinsData): Int = max(1, max(data.counts.maxOfOrNull { it ?: 0 } ?: 0, data.usualHigh))

private val RATE_STYLE = BarStyle(gap = 0.dp, corner = 1.5.dp, minFill = 2.dp, stubHeight = 0.dp)

/**
 * The rate of an event per 3 hour bin over a week, as in the incident screens: bars (4.2 dp wide) for the
 * bins with events, the usual range as a soft band with its label at the right, a base line, a ring above
 * the bar of an incident bin and the weekday centred under its 8 bins.
 */
@Composable
fun RateBins(data: RateBinsData, modifier: Modifier = Modifier, height: Dp = 94.dp) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val top = remember(data) { rateBinsScaleMax(data) }
    val marks = rememberIncidentMarkColors(data.incidents, colors.surface1)
    val usualLabel = text.get(R.string.design_chart_kit_rate_usual, data.usualLow, data.usualHigh)
    val summary = remember(data, text) {
        text.plural(R.plurals.design_chart_kit_rate_bins_summary, data.counts.sumOf { it ?: 0 }, data.dayLabels.size)
    }
    val labelH = remember(measurer, type) { measurer.measure("Tue", type.chartAxis).size.height }
    val total = with(density) { height + labelH.toDp() + 4.dp }
    androidx.compose.foundation.layout.Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(total)
            .chartSummary(summary)
            .drawWithCache {
                val plotH = height.toPx()
                val bins = data.counts.size
                val slot = if (bins == 0) 0f else size.width / bins
                val barW = min(4.2.dp.toPx(), slot * 0.8f)
                val baseY = plotH - 4.dp.toPx()
                val roomTop = 18.dp.toPx()
                val scale = (baseY - roomTop) / top
                val usual = measurer.measure(usualLabel, type.chartAxis.copy(color = colors.text4))
                val days = data.dayLabels.map { measurer.measure(it, type.chartAxis.copy(color = colors.text4)) }
                onDrawBehind {
                    val bandTop = baseY - data.usualHigh * scale
                    drawRoundRect(
                        colors.text1.copy(alpha = 0.06f), Offset(0f, bandTop),
                        Size(size.width, baseY - bandTop), CornerRadius(4.dp.toPx()),
                    )
                    drawText(usual, topLeft = Offset(size.width - usual.size.width, bandTop - usual.size.height - 1.dp.toPx()))
                    drawLine(colors.line, Offset(0f, baseY), Offset(size.width, baseY), strokeWidth = 1.dp.toPx())
                    data.counts.forEachIndexed { i, c ->
                        val x = i * slot + (slot - barW) / 2f
                        // A bin with no events draws no bar, but an incident in it still gets its mark on the base line.
                        val h = if (c == null || c <= 0) 0f else max(2.dp.toPx(), c * scale)
                        if (h > 0f) drawRoundRect(colors.text2, Offset(x, baseY - h), Size(barW, h), CornerRadius(1.5.dp.toPx()))
                        data.incidents.getOrNull(i)?.let { level ->
                            drawIncidentMark(
                                Offset(x + barW / 2f, max(6.dp.toPx(), baseY - h - 7.dp.toPx())), level, marks,
                                IncidentMarkSize(dotRadiusDp = 5f, ringRadiusDp = 3.75f, ringStrokeDp = 2.5f, haloDp = 0f),
                            )
                        }
                    }
                    days.forEachIndexed { d, layout ->
                        val centre = (d * RATE_BINS_PER_DAY + RATE_BINS_PER_DAY / 2f) * slot
                        drawText(layout, topLeft = Offset((centre - layout.size.width / 2f).coerceIn(0f, size.width - layout.size.width), plotH + 4.dp.toPx()))
                    }
                }
            },
    )
}

/** One restart on [RestartWeek]. */
@Immutable
data class RestartMark(
    /** Index of the day, 0 for the oldest. */
    val dayIndex: Int,
    /** Time of the restart as a share of its day, 0 to 1. */
    val dayFraction: Float,
    /** A filled dot for a restart of the part that came back on its own, a ring for the other kind. */
    val filled: Boolean,
)

/** Data of [RestartWeek]. */
@Immutable
data class RestartWeekData(val dayLabels: List<String>, val restarts: List<RestartMark>)

/**
 * The restarts of the last 7 days, as in the Monitoring crash screen: one tile of 30 dp per day, a dot
 * (radius 5.5) or a ring (radius 4.5) at the time of each restart, and the weekday under each tile. The
 * marks use the strong text colour, not a severity colour.
 */
@Composable
fun RestartWeek(data: RestartWeekData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val summary = remember(data, text) { text.plural(R.plurals.design_chart_kit_restarts_summary, data.restarts.size, data.dayLabels.size) }
    val labelH = remember(measurer, type) { measurer.measure("Tue", type.chartAxis).size.height }
    val total = with(density) { 30.dp + 6.dp + 4.dp + labelH.toDp() }
    androidx.compose.foundation.layout.Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(total)
            .chartSummary(summary)
            .drawWithCache {
                // No days: nothing to draw (the summary still says 0 restarts in 0 days).
                val n = data.dayLabels.size
                val gap = 2.dp.toPx()
                val tileW = if (n == 0) 0f else (size.width - gap * (n - 1)) / n
                val tileTop = 4.dp.toPx()
                val tileH = 30.dp.toPx()
                val labels = data.dayLabels.map { measurer.measure(it, type.chartAxis.copy(color = colors.text4)) }
                fun tileLeft(i: Int) = (if (rtl) n - 1 - i else i) * (tileW + gap)
                onDrawBehind {
                    for (i in 0 until n) {
                        drawRoundRect(colors.surface2, Offset(tileLeft(i), tileTop), Size(tileW, tileH), CornerRadius(8.dp.toPx()))
                        val l = labels[i]
                        drawText(l, topLeft = Offset(tileLeft(i) + (tileW - l.size.width) / 2f, tileTop + tileH + 6.dp.toPx()))
                    }
                    for (r in data.restarts) {
                        if (r.dayIndex !in 0 until n) continue
                        val f = r.dayFraction.coerceIn(0f, 1f)
                        val inner = tileW - 16.dp.toPx()
                        val x = tileLeft(r.dayIndex) + 8.dp.toPx() + inner * (if (rtl) 1f - f else f)
                        val centre = Offset(x, tileTop + tileH / 2f)
                        if (r.filled) {
                            drawCircle(colors.surface2, 5.5.dp.toPx() + 2.dp.toPx(), centre)
                            drawCircle(colors.text1, 5.5.dp.toPx(), centre)
                        } else {
                            drawCircle(colors.text1, 4.5.dp.toPx(), centre, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                        }
                    }
                }
            },
    )
}

/** One mark on [ReplayWeek]. */
@Immutable
data class ReplayMark(
    /** Position in days from the start of the oldest day, 0 up to the number of days. */
    val atDays: Float,
    val level: ChartMarkLevel,
)

/** Data of [ReplayWeek]. */
@Immutable
data class ReplayWeekData(val dayLabels: List<String>, val marks: List<ReplayMark>)

/**
 * The result of a replay over a week, as in the Research replay screen: one bar of 10 dp in a quiet tone with a
 * thin divider between days, a dot (threat, radius 5.5) or a ring (suspicious, radius 4.6) at
 * each mark, and the weekday label under each day.
 */
@Composable
fun ReplayWeek(data: ReplayWeekData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val marks = rememberIncidentMarkColors(data.marks.map { it.level }, colors.bg)
    val summary = remember(data, text) { text.plural(R.plurals.design_chart_kit_replay_summary, data.marks.size, data.dayLabels.size) }
    val labelH = remember(measurer, type) { measurer.measure("Tue", type.chartAxis).size.height }
    val total = with(density) { 8.dp + 10.dp + 6.dp + labelH.toDp() }
    androidx.compose.foundation.layout.Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(total)
            .chartSummary(summary)
            .drawWithCache {
                val n = data.dayLabels.size.coerceAtLeast(1)
                val barTop = 8.dp.toPx()
                val barH = 10.dp.toPx()
                val labels = data.dayLabels.map { measurer.measure(it, type.chartAxis.copy(color = colors.text3)) }
                fun x(days: Float): Float {
                    val f = (days / n).coerceIn(0f, 1f)
                    return size.width * (if (rtl) 1f - f else f)
                }
                onDrawBehind {
                    drawRoundRect(colors.surface3, Offset(0f, barTop), Size(size.width, barH), CornerRadius(3.dp.toPx()))
                    for (i in 1 until n) {
                        val dx = x(i.toFloat())
                        drawLine(colors.bg, Offset(dx, barTop - 2.dp.toPx()), Offset(dx, barTop + barH + 2.dp.toPx()), strokeWidth = 1.5.dp.toPx())
                    }
                    for (m in data.marks) {
                        drawIncidentMark(
                            Offset(x(m.atDays), barTop + barH / 2f), m.level, marks,
                            IncidentMarkSize(dotRadiusDp = 5.5f, ringRadiusDp = 4.6f, ringStrokeDp = 1.8f, haloDp = 1.5f),
                        )
                    }
                    labels.forEachIndexed { i, l ->
                        drawText(l, topLeft = Offset(x(i + 0.5f) - l.size.width / 2f, barTop + barH + 6.dp.toPx()))
                    }
                }
            },
    )
}
