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
import dev.nightjar.mast.ui.design.chart.core.IncidentMarkSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.max
import kotlin.math.min

/** Protection level that a bar shows. */
enum class ProtectionLevel { Watch, Guard, Lockdown }

/** Minutes in a day. */
const val MINUTES_PER_DAY: Int = 1_440

/** A window with a level. [toMinute] before [fromMinute] means the window runs past midnight. */
@Immutable
data class LevelWindow(val fromMinute: Int, val toMinute: Int, val level: ProtectionLevel) {
    init {
        require(fromMinute in 0 until MINUTES_PER_DAY && toMinute in 0..MINUTES_PER_DAY) { "Minutes are inside one day" }
    }
}

/** One run of one level, in minutes of the day. */
@Immutable
data class LevelRun(val fromMinute: Int, val toMinute: Int, val level: ProtectionLevel)

/**
 * The level of every minute of a day as runs: [default] where no window applies, and the window
 * level elsewhere. A later window in [windows] wins over an earlier one. A window that runs past
 * midnight covers the end and the start of the day. Neighbouring runs of the same level join.
 */
fun levelRuns(windows: List<LevelWindow>, default: ProtectionLevel): List<LevelRun> {
    val minutes = Array(MINUTES_PER_DAY) { default }
    for (w in windows) {
        if (w.fromMinute == w.toMinute) continue
        if (w.toMinute > w.fromMinute) {
            for (m in w.fromMinute until w.toMinute) minutes[m] = w.level
        } else {
            for (m in w.fromMinute until MINUTES_PER_DAY) minutes[m] = w.level
            for (m in 0 until w.toMinute) minutes[m] = w.level
        }
    }
    val out = ArrayList<LevelRun>()
    var start = 0
    for (m in 1..MINUTES_PER_DAY) {
        if (m == MINUTES_PER_DAY || minutes[m] != minutes[start]) {
            out += LevelRun(start, m, minutes[start])
            start = m
        }
    }
    return out
}

/** Fill colour of [level]: Watch is the quietest tone, Guard a mid tone, Lockdown the strongest. No accent, no severity hue. */
internal fun NjColors.levelColour(level: ProtectionLevel): Color = when (level) {
    ProtectionLevel.Watch -> surface4
    ProtectionLevel.Guard -> text3
    ProtectionLevel.Lockdown -> text1
}

/** Legend entries for the three levels, with the labels [label] gives for each. */
@Composable
fun protectionLevelLegend(label: (ProtectionLevel) -> String): List<LegendItem> {
    val colors = NjMastTheme.colors
    return ProtectionLevel.entries.map { LegendItem(label(it), LegendSwatch.Fill(colors.levelColour(it))) }
}

/** One weekday of [ScheduleWeekBars]. */
@Immutable
data class ScheduleDay(
    /** Short label at the start of the row, for example "Mon". */
    val label: String,
    /** Windows of this day. */
    val windows: List<LevelWindow>,
    /** True for today. Its label is stronger and it shows the now marker. */
    val today: Boolean = false,
)

/** Data of [ScheduleWeekBars]. */
@Immutable
data class ScheduleWeekData(
    val days: List<ScheduleDay>,
    /** Level where no window applies. */
    val defaultLevel: ProtectionLevel,
    /** Minute of the day now, for the marker on today's row. Null for none. */
    val nowMinute: Int? = null,
)

/** One row of the week, in pixels. */
@Immutable
data class ScheduleRowGeometry(val top: Float, val runs: List<Pair<Rect, ProtectionLevel>>, val nowX: Float?)

/** Pixel sizes of the week bars. */
@Immutable
data class ScheduleMetrics(val width: Float, val labelWidth: Float, val rowHeight: Float, val rowGap: Float)

/** The week bars in pixels. Each row draws at most 4 runs per window, so cost follows the number of windows. */
fun scheduleWeekGeometry(data: ScheduleWeekData, m: ScheduleMetrics, rtl: Boolean): List<ScheduleRowGeometry> {
    val left = if (rtl) 0f else m.labelWidth
    val right = if (rtl) m.width - m.labelWidth else m.width
    fun x(minute: Int): Float {
        val f = minute.coerceIn(0, MINUTES_PER_DAY).toFloat() / MINUTES_PER_DAY
        return left + (right - left) * (if (rtl) 1f - f else f)
    }
    return data.days.mapIndexed { i, day ->
        val top = i * (m.rowHeight + m.rowGap)
        val runs = levelRuns(day.windows, data.defaultLevel).map { r ->
            val a = x(r.fromMinute)
            val b = x(r.toMinute)
            Rect(min(a, b), top, max(a, b), top + m.rowHeight) to r.level
        }
        ScheduleRowGeometry(top, runs, if (day.today) data.nowMinute?.let { x(it) } else null)
    }
}

private val ROW_HEIGHT = 14.dp
private val ROW_GAP = 6.dp
private val LABEL_MIN = 36.dp
private val AXIS_GAP = 6.dp
private val TRACK_CORNER = 4.dp
private val NOW_ROOM = 16.dp

/** Mono text of 10 sp for times, as in the mockups. */
@Composable
private fun monoTimeStyle(colour: Color): androidx.compose.ui.text.TextStyle =
    NjMastTheme.type.mono.copy(fontSize = 10.sp, lineHeight = 12.sp, color = colour)

/** "14:02" from a minute of the day. */
fun clockOfMinute(minute: Int): String = "%02d:%02d".format(minute / 60, minute % 60)

/**
 * The level of each hour on each weekday, as in the Protect schedule screen: one bar per day from 00 to
 * 24 clipped to one rounded track with square runs inside (Watch, Guard and Lockdown in three tones, see
 * [protectionLevelLegend]), a marker for now on today's row with its time above, and the mono axis
 * 00, 06, 12, 18 and 24.
 */
@Composable
fun ScheduleWeekBars(data: ScheduleWeekData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val summary = remember(data, text) { scheduleSummary(data, text) }
    val monoAxis = monoTimeStyle(colors.text3)
    val monoNow = monoTimeStyle(colors.text2)
    val axisH = remember(measurer, monoAxis) { measurer.measure("00", monoAxis).size.height }
    val labelWidth = remember(data, measurer, type, density) {
        val widest = data.days.maxOfOrNull { measurer.measure(it.label, type.sub).size.width } ?: 0
        max(with(density) { LABEL_MIN.roundToPx() }, widest + with(density) { 8.dp.roundToPx() })
    }
    val rows = data.days.size
    val hasNow = data.nowMinute != null && data.days.any { it.today }
    val height = with(density) {
        if (rows == 0) 0.dp else (
            (if (hasNow) NOW_ROOM else 0.dp) + ROW_HEIGHT * rows + ROW_GAP * (rows - 1) + AXIS_GAP + axisH.toDp()
            )
    }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .drawWithCache {
                val top = if (hasNow) NOW_ROOM.toPx() else 0f
                val m = ScheduleMetrics(size.width, labelWidth.toFloat(), ROW_HEIGHT.toPx(), ROW_GAP.toPx())
                val geometry = scheduleWeekGeometry(data, m, rtl).map { row ->
                    ScheduleRowGeometry(
                        row.top + top,
                        row.runs.map { (r, l) -> r.translate(Offset(0f, top)) to l },
                        row.nowX,
                    )
                }
                val labels = data.days.map {
                    measurer.measure(
                        it.label,
                        type.sub.copy(color = if (it.today) colors.text1 else colors.text3, fontWeight = if (it.today) FontWeight.Medium else null),
                    )
                }
                val left = if (rtl) 0f else m.labelWidth
                val right = if (rtl) size.width - m.labelWidth else size.width
                val axis = listOf(0, 6, 12, 18, 24).map { h ->
                    val f = h / 24f
                    Triple(
                        measurer.measure("%02d".format(h), monoAxis),
                        left + (right - left) * (if (rtl) 1f - f else f),
                        h,
                    )
                }
                val nowLabel = data.nowMinute?.let { measurer.measure(clockOfMinute(it), monoNow) }
                val corner = CornerRadius(TRACK_CORNER.toPx())
                onDrawBehind {
                    geometry.forEachIndexed { i, row ->
                        val label = labels[i]
                        drawText(
                            label,
                            topLeft = Offset(if (rtl) size.width - label.size.width else 0f, row.top + (m.rowHeight - label.size.height) / 2f),
                        )
                        val track = Path().apply { addRoundRect(RoundRect(Rect(left, row.top, right, row.top + m.rowHeight), corner)) }
                        clipPath(track) {
                            for ((rect, level) in row.runs) {
                                drawRect(colors.levelColour(level), rect.topLeft, Size(rect.width, rect.height))
                            }
                        }
                        row.nowX?.let { x ->
                            val y1 = row.top - 6.dp.toPx()
                            val y2 = row.top + m.rowHeight + 4.dp.toPx()
                            drawLine(colors.bg, Offset(x, y1), Offset(x, y2), strokeWidth = 3.dp.toPx())
                            drawLine(colors.text1, Offset(x, y1), Offset(x, y2), strokeWidth = 1.5.dp.toPx())
                            nowLabel?.let {
                                drawText(it, topLeft = Offset((x - it.size.width / 2f).coerceIn(0f, size.width - it.size.width), y1 - it.size.height - 1.dp.toPx()))
                            }
                        }
                    }
                    val y = top + rows * m.rowHeight + (rows - 1).coerceAtLeast(0) * m.rowGap + AXIS_GAP.toPx()
                    for ((layout, x, hour) in axis) {
                        val lx = when (hour) {
                            0 -> left
                            24 -> right - layout.size.width
                            else -> x - layout.size.width / 2f
                        }
                        drawText(layout, topLeft = Offset(lx.coerceIn(0f, size.width - layout.size.width), y))
                    }
                }
            },
    )
}

private fun scheduleSummary(data: ScheduleWeekData, text: TimeChartText): String {
    if (data.days.isEmpty()) return text.get(R.string.design_chart_kit_schedule_none)
    val windows = data.days.sumOf { it.windows.size }
    return if (windows == 0) {
        text.get(R.string.design_chart_kit_schedule_default_only, levelName(data.defaultLevel, text))
    } else {
        text.plural(R.plurals.design_chart_kit_schedule_windows, windows, levelName(data.defaultLevel, text))
    }
}

private fun levelName(level: ProtectionLevel, text: TimeChartText): String = text.get(
    when (level) {
        ProtectionLevel.Watch -> R.string.design_chart_kit_level_watch
        ProtectionLevel.Guard -> R.string.design_chart_kit_level_guard
        ProtectionLevel.Lockdown -> R.string.design_chart_kit_level_lockdown
    },
)

/** A labelled time on the attack example strip, at [minute] after the start of the strip. */
@Immutable
data class StripTime(val minute: Int, val label: String)

/** Data of [AttackExampleStrip]. */
@Immutable
data class AttackExampleData(
    /** Length of the strip in minutes. */
    val lengthMinutes: Int,
    /** Level runs over the strip, in minutes from the start. */
    val runs: List<LevelRun>,
    /** Minute of the attack. It draws as a filled dot. */
    val attackMinute: Int,
    /** Labelled times under the strip: for example the attack and the return to the old level. */
    val times: List<StripTime>,
) {
    init {
        require(lengthMinutes > 0) { "The strip needs a length" }
    }
}

/** The strip in pixels. */
@Immutable
data class AttackExampleGeometry(val runs: List<Pair<Rect, ProtectionLevel>>, val attack: Offset, val timeXs: List<Float>)

/** Computes the geometry of [data] in [width] by [barHeight] pixels. Times and runs outside the strip are held at its edges. */
fun attackExampleGeometry(data: AttackExampleData, width: Float, barHeight: Float, rtl: Boolean): AttackExampleGeometry {
    fun x(minute: Int): Float {
        val f = (minute.toFloat() / data.lengthMinutes).coerceIn(0f, 1f)
        return width * (if (rtl) 1f - f else f)
    }
    val runs = data.runs.filter { it.toMinute > it.fromMinute }.map { r ->
        val a = x(r.fromMinute)
        val b = x(r.toMinute)
        Rect(min(a, b), 0f, max(a, b), barHeight) to r.level
    }
    return AttackExampleGeometry(runs, Offset(x(data.attackMinute), barHeight / 2f), data.times.map { x(it.minute) })
}

private val EXAMPLE_BAR = 14.dp
private val EXAMPLE_TOP = 14.dp
private val EXAMPLE_CORNER = 4.dp
private val EXAMPLE_TICK_WIDTH = 1.5.dp
private val EXAMPLE_TICK_HEIGHT = 22.dp
private val EXAMPLE_LABEL_GAP = 6.dp

/**
 * An example of what a rule does on an attack, as in the Protect on-attack screen: one bar of 14 dp
 * clipped to a rounded track (Guard in the mid tone, Lockdown in the strong tone), an accent tick at
 * each change of level, a dot above the bar where the attack happens and the mono times under it. It
 * is an example, not data from this phone.
 */
@Composable
fun AttackExampleStrip(data: AttackExampleData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val marks = rememberIncidentMarkColors(listOf(ChartMarkLevel.Bad), colors.bg)
    val summary = remember(data, text) {
        text.get(R.string.design_chart_kit_attack_example, text.list(data.times) { it.label })
    }
    val mono = monoTimeStyle(colors.text3)
    val timeH = remember(measurer, mono) { measurer.measure("00:00", mono).size.height }
    val height = with(density) { EXAMPLE_TOP + EXAMPLE_BAR + EXAMPLE_LABEL_GAP + timeH.toDp() + 2.dp }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .drawWithCache {
                val barTop = EXAMPLE_TOP.toPx()
                val g = attackExampleGeometry(data, size.width, EXAMPLE_BAR.toPx(), rtl)
                val labels = data.times.map { measurer.measure(it.label, mono) }
                val track = Path().apply {
                    addRoundRect(RoundRect(Rect(0f, barTop, size.width, barTop + EXAMPLE_BAR.toPx()), CornerRadius(EXAMPLE_CORNER.toPx())))
                }
                val tickW = EXAMPLE_TICK_WIDTH.toPx()
                onDrawBehind {
                    clipPath(track) {
                        drawRect(colors.levelColour(ProtectionLevel.Guard), Offset(0f, barTop), Size(size.width, EXAMPLE_BAR.toPx()))
                        for ((rect, level) in g.runs) {
                            if (level != ProtectionLevel.Guard) {
                                drawRect(colors.levelColour(level), Offset(rect.left, barTop), Size(rect.width, rect.height))
                            }
                        }
                    }
                    // An accent tick at every change of level.
                    val edges = g.runs.flatMap { listOf(it.first.left, it.first.right) }
                        .filter { it > 0.5f && it < size.width - 0.5f }.distinct()
                    val tickTop = barTop - 4.dp.toPx()
                    for (x in edges) {
                        drawRect(colors.primary, Offset(x - tickW / 2f, tickTop), Size(tickW, EXAMPLE_TICK_HEIGHT.toPx()))
                    }
                    drawIncidentMark(Offset(g.attack.x, 4.dp.toPx()), ChartMarkLevel.Bad, marks, IncidentMarkSize(dotRadiusDp = 4f, haloDp = 0f))
                    val y = barTop + EXAMPLE_BAR.toPx() + EXAMPLE_LABEL_GAP.toPx()
                    labels.forEachIndexed { i, layout ->
                        val x = (g.timeXs[i] - layout.size.width / 2f).coerceIn(0f, max(0f, size.width - layout.size.width))
                        drawText(layout, topLeft = Offset(x, y))
                    }
                }
            },
    )
}
