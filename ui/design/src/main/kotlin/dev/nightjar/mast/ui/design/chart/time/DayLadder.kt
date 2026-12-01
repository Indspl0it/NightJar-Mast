package dev.nightjar.mast.ui.design.chart.time

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawChangeTick
import dev.nightjar.mast.ui.design.chart.core.IncidentMarkSize
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** One incident on a ladder: a filled dot (threat) or a ring (suspicious). */
@Immutable
data class LadderMark(val atMillis: Long, val level: ChartMarkLevel, val label: String? = null)

/** One SIM of the [DayLadder]. */
@Immutable
data class LadderSim(
    /** Title above the ladder, for example "SIM 1 · Carrier A". */
    val title: String,
    /** Network type spans of the day. Time that no span covers is not watching. */
    val spans: List<ChartSpan<ChartNetworkType>>,
    /** Incidents of this SIM. */
    val marks: List<LadderMark> = emptyList(),
    /** Times of cell changes. They draw as small dots on the ladder line. */
    val cellChanges: List<Long> = emptyList(),
    /** Times when NightJar changed a setting. They draw as accent ticks. */
    val nightJarChanges: List<Long> = emptyList(),
    /** Time ranges, in epoch milliseconds, in which traffic was not encrypted. The line draws dashed. */
    val notEncrypted: List<LongRange> = emptyList(),
)

/** Data of [DayLadder]. */
@Immutable
data class DayLadderData(
    val date: LocalDate,
    val zone: ZoneId,
    /** Current time, epoch milliseconds. Time after it is not drawn. */
    val nowMillis: Long,
    val sims: List<LadderSim>,
)

/** Pixel sizes of the ladder layout. */
@Immutable
data class LadderMetrics(
    val width: Float,
    /** Height of the SIM title above the grid. */
    val titleHeight: Float,
    /** Distance between two rows. */
    val rowPitch: Float,
    /** Room above the first row and below the last one. */
    val gridPadTop: Float,
    val gridPadBottom: Float,
    val simGap: Float,
    val minPiece: Float,
    /** Smallest distance between two inline network labels. */
    val labelGap: Float,
)

/** One horizontal piece of the ladder line. */
@Immutable
data class LadderSegment(val x1: Float, val x2: Float, val y: Float, val type: ChartNetworkType, val dashed: Boolean)

/** One vertical riser between two levels. It draws in the colour of the network it goes to. */
@Immutable
data class LadderRiser(val x: Float, val y1: Float, val y2: Float, val to: ChartNetworkType)

/** One incident mark with its inline label. */
@Immutable
data class LadderMarkGeometry(val at: Offset, val level: ChartMarkLevel, val label: String?)

/** One SIM ladder, as pixels. */
@Immutable
data class LadderSimGeometry(
    val top: Float,
    val bottom: Float,
    /** The four rows, best network first, with their y. */
    val rows: List<Pair<ChartNetworkType, Float>>,
    val segments: List<LadderSegment>,
    val risers: List<LadderRiser>,
    val hatch: List<Rect>,
    val marks: List<LadderMarkGeometry>,
    val cellDots: List<Offset>,
    val changeXs: List<Float>,
    /** Start of each run, for the inline network label: x of the run and its network. */
    val labels: List<Pair<Float, ChartNetworkType>>,
    val gridTop: Float,
    val gridBottom: Float,
)

/** The ladder chart, as pixels. */
@Immutable
data class DayLadderGeometry(
    val sims: List<LadderSimGeometry>,
    val height: Float,
    val right: Float,
    val nowX: Float?,
)

/** The four rows of every ladder, best network first. */
val LADDER_LEVELS: List<ChartNetworkType> = listOf(
    ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.ThreeG, ChartNetworkType.TwoG,
)

/**
 * Snaps a not-encrypted range edge to the nearest pixel column edge. The line merges spans per pixel
 * column and a mixed column goes to the state with the most time in it, so an edge at a span change
 * that is not snapped dashes a sliver of the neighbour network. Half a column goes to the right edge,
 * which matches the first-state-wins tie of the column merge.
 */
fun snapToPixelColumn(x: Float): Float = floor(x + 0.5f)
/**
 * Splits [x1]..[x2] at the borders of [ranges] (pixel ranges). Each result piece says whether it lies
 * inside a range. Pieces come in order and cover the whole span.
 */
fun splitByRanges(x1: Float, x2: Float, ranges: List<ClosedFloatingPointRange<Float>>): List<Triple<Float, Float, Boolean>> {
    if (x2 <= x1) return emptyList()
    val cuts = sortedSetOf(x1, x2)
    for (r in ranges) {
        if (r.start > x1 && r.start < x2) cuts += r.start
        if (r.endInclusive > x1 && r.endInclusive < x2) cuts += r.endInclusive
    }
    val points = cuts.toList()
    val out = ArrayList<Triple<Float, Float, Boolean>>()
    for (i in 0 until points.size - 1) {
        val a = points[i]
        val b = points[i + 1]
        val mid = (a + b) / 2f
        out += Triple(a, b, ranges.any { mid >= it.start && mid <= it.endInclusive })
    }
    return out
}

/**
 * Computes the ladder geometry once per [data] and size. The line has at most one piece per pixel
 * column; a short drop to 3G or 2G widens to [LadderMetrics.minPiece] and draws on top. Time runs left
 * to right in every layout direction, as on a clock face.
 */
fun dayLadderGeometry(data: DayLadderData, m: LadderMetrics): DayLadderGeometry {
    val start = dayStartMillis(data.date, data.zone)
    val end = dayEndMillis(data.date, data.zone)
    val scale = timeAxis(start, end, 0f, m.width, rtl = false)
    val observedEnd = data.nowMillis.coerceIn(start, end)
    val nowX = if (data.nowMillis in start until end) scale.map(data.nowMillis) else null
    var y = 0f
    val sims = ArrayList<LadderSimGeometry>()
    for (sim in data.sims) {
        val fitted = fitToWindow(sim.spans, start, observedEnd)
        val gridTop = y + m.titleHeight
        val rowYs = LADDER_LEVELS.mapIndexed { i, type -> type to gridTop + m.gridPadTop + m.rowPitch * (i + 0.5f) }
        val gridBottom = gridTop + m.gridPadTop + m.rowPitch * LADDER_LEVELS.size + m.gridPadBottom
        fun rowY(type: ChartNetworkType): Float = rowYs.first { it.first == type }.second
        val dashRanges = sim.notEncrypted.map { r ->
            val a = scale.mapClamped(r.first)
            val b = scale.mapClamped(r.last)
            snapToPixelColumn(min(a, b))..snapToPixelColumn(max(a, b))
        }
        val segments = ArrayList<LadderSegment>()
        val risers = ArrayList<LadderRiser>()
        val hatch = ArrayList<Rect>()
        val labels = ArrayList<Pair<Float, ChartNetworkType>>()
        var previous: Pair<Float, ChartNetworkType>? = null
        var lastLabelX = -m.labelGap
        for (piece in mergeToPixelColumns(fitted, scale)) {
            when (val state = piece.state) {
                is SpanState.Known -> {
                    val py = rowY(state.value)
                    for ((a, b, dashed) in splitByRanges(piece.left, piece.right, dashRanges)) {
                        segments += LadderSegment(a, b, py, state.value, dashed)
                    }
                    val p = previous
                    if (p != null && p.second != state.value) {
                        risers += LadderRiser(piece.left, rowY(p.second), py, state.value)
                    }
                    if (p == null || p.second != state.value) {
                        if (piece.left - lastLabelX >= m.labelGap) {
                            labels += piece.left to state.value
                            lastLabelX = piece.left
                        }
                    }
                    previous = piece.right to state.value
                }
                SpanState.Unknown -> {
                    hatch += Rect(piece.left, gridTop, piece.right, gridBottom)
                    previous = null
                }
            }
        }
        for (run in widenedRuns(fitted, scale, m.minPiece, 0f, m.width) { it == ChartNetworkType.TwoG || it == ChartNetworkType.ThreeG }) {
            val type = (run.state as SpanState.Known).value
            // A widened run is a few pixels wide; it draws dashed as a whole when its time touches a not-encrypted range.
            val dashed = dashRanges.any { it.start <= run.right && it.endInclusive >= run.left }
            segments += LadderSegment(run.left, run.right, rowY(type), type, dashed)
        }
        fun yAt(at: Long): Float {
            val span = fitted.firstOrNull { at >= it.startMillis && at < it.endMillis }
            val known = (span?.state as? SpanState.Known)?.value
            return if (known != null) rowY(known) else (gridTop + gridBottom) / 2f
        }
        val marks = sim.marks.filter { it.atMillis in start until end }
            .map { LadderMarkGeometry(Offset(scale.map(it.atMillis), yAt(it.atMillis)), it.level, it.label) }
        val dots = sim.cellChanges.filter { it in start until end }.map { Offset(scale.map(it), yAt(it)) }
        val changes = sim.nightJarChanges.filter { it in start until end }.map { scale.map(it) }
        sims += LadderSimGeometry(y, gridBottom, rowYs, segments, risers, hatch, marks, dots, changes, labels, gridTop, gridBottom)
        y = gridBottom + m.simGap
    }
    val total = if (sims.isEmpty()) 0f else y - m.simGap
    return DayLadderGeometry(sims, total, m.width, nowX)
}

private val ROW_PITCH = 14.dp
// Room above the 5G row for its inline network label, so the label never touches the SIM title.
private val GRID_PAD_TOP = 12.dp
private val GRID_PAD_BOTTOM = 3.dp
private val SIM_GAP = 12.dp
private val LINE_WIDTH = 3.dp
private val AXIS_GAP = 8.dp
private val TITLE_GAP = 4.dp
private val MIN_PIECE = 3.dp
private val CELL_DOT = 3.4.dp
private val CELL_DOT_HALO = 2.dp
private val LABEL_GAP = 28.dp
private val DASH_ON = 4.dp
private val DASH_OFF = 3.dp

/**
 * The network ladder of one day, one ladder per SIM, as in the Timeline day screen. The grid always has
 * four rows (5G, 4G, 3G, 2G) with a guide on each and vertical guides at 06, 12 and 18. The step line is
 * 3 dp in the network colour with the network name at the start of each run. An incident is a mark of
 * radius 6 with its label beside it, a NightJar change is an accent tick, a cell change is a small dot,
 * traffic that was not encrypted is a dashed line (4 on, 3 off) and time with no data is hatched. A dotted
 * line marks now. Time always runs left to right.
 */
@Composable
fun DayLadder(data: DayLadderData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val summary = remember(data, text) { dayLadderSummary(data, text) }
    val levels = remember(data) { data.sims.flatMap { s -> s.marks.map { it.level } } }
    val marks = rememberIncidentMarkColors(levels, colors.surface1)
    val titleHeight = remember(measurer, type) { measurer.measure("SIM", type.sub).size.height }
    val axisHeight = remember(measurer, type) { measurer.measure("00", type.chartAxis).size.height }
    val nowLabel = text.get(R.string.design_chart_time_now)
    val height = with(density) {
        if (data.sims.isEmpty()) {
            0.dp
        } else {
            val grid = GRID_PAD_TOP.toPx() + ROW_PITCH.toPx() * LADDER_LEVELS.size + GRID_PAD_BOTTOM.toPx()
            ((grid + titleHeight + TITLE_GAP.toPx()) * data.sims.size + SIM_GAP.toPx() * (data.sims.size - 1) +
                AXIS_GAP.toPx() + axisHeight).toDp()
        }
    }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .drawWithCache {
                val metrics = LadderMetrics(
                    width = size.width,
                    titleHeight = titleHeight + TITLE_GAP.toPx(),
                    rowPitch = ROW_PITCH.toPx(),
                    gridPadTop = GRID_PAD_TOP.toPx(),
                    gridPadBottom = GRID_PAD_BOTTOM.toPx(),
                    simGap = SIM_GAP.toPx(),
                    minPiece = MIN_PIECE.toPx(),
                    labelGap = LABEL_GAP.toPx(),
                )
                val g = dayLadderGeometry(data, metrics)
                val titles = data.sims.map { measurer.measure(it.title, type.sub.copy(color = colors.text2)) }
                val netLabels = HashMap<ChartNetworkType, androidx.compose.ui.text.TextLayoutResult>()
                for (t in LADDER_LEVELS) {
                    netLabels[t] = measurer.measure(
                        text.network(t),
                        type.chartAxis.copy(color = colors.networkRampColor(t), fontWeight = FontWeight.Medium),
                    )
                }
                val markLabels = g.sims.map { sim ->
                    sim.marks.map { mk -> mk.label?.let { measurer.measure(it, type.sub.copy(color = colors.text1, fontWeight = FontWeight.Medium)) } }
                }
                val axis = listOf(0 to "00", 12 to "12", 24 to "24").map { (h, s) ->
                    Triple(measurer.measure(s, type.chartAxis.copy(color = colors.text3)), size.width * h / 24f, h)
                }
                val nowLayout = measurer.measure(nowLabel, type.chartAxis.copy(color = colors.text2))
                val lineWidth = LINE_WIDTH.toPx()
                val dash = PathEffect.dashPathEffect(floatArrayOf(DASH_ON.toPx(), DASH_OFF.toPx()))
                val rampColours = HashMap<ChartNetworkType, Color>()
                onDrawBehind {
                    g.sims.forEachIndexed { i, sim ->
                        drawText(titles[i], topLeft = Offset(0f, sim.top))
                        for ((_, ry) in sim.rows) drawLine(colors.line, Offset(0f, ry), Offset(g.right, ry), strokeWidth = 1.dp.toPx())
                        for (h in listOf(6, 12, 18)) {
                            val x = g.right * h / 24f
                            drawLine(colors.line, Offset(x, sim.gridTop + 2.dp.toPx()), Offset(x, sim.gridBottom - 2.dp.toPx()), strokeWidth = 1.dp.toPx())
                        }
                        for (rect in sim.hatch) drawUnknownSpan(rect, colors.text4)
                        for (riser in sim.risers) {
                            drawLine(
                                rampColours.getOrPut(riser.to) { colors.networkRampColor(riser.to) },
                                Offset(riser.x, riser.y1), Offset(riser.x, riser.y2),
                                strokeWidth = lineWidth, cap = StrokeCap.Round,
                            )
                        }
                        for (s in sim.segments) {
                            drawLine(
                                color = rampColours.getOrPut(s.type) { colors.networkRampColor(s.type) },
                                start = Offset(s.x1, s.y),
                                end = Offset(s.x2, s.y),
                                strokeWidth = lineWidth,
                                cap = if (s.dashed) StrokeCap.Butt else StrokeCap.Round,
                                pathEffect = if (s.dashed) dash else null,
                            )
                        }
                        for ((x, t) in sim.labels) {
                            val layout = netLabels.getValue(t)
                            val ry = sim.rows.first { it.first == t }.second
                            drawText(layout, topLeft = Offset((x + 2.dp.toPx()).coerceAtMost(g.right - layout.size.width), ry - 6.dp.toPx() - layout.size.height))
                        }
                        for (x in sim.changeXs) drawChangeTick(x, sim.gridTop, sim.gridBottom, colors.primary)
                        for (dot in sim.cellDots) {
                            drawCircle(colors.surface1, CELL_DOT.toPx() + CELL_DOT_HALO.toPx(), dot)
                            drawCircle(colors.text1, CELL_DOT.toPx(), dot)
                        }
                        sim.marks.forEachIndexed { k, mk ->
                            drawIncidentMark(mk.at, mk.level, marks, IncidentMarkSize.Ladder)
                            markLabels[i][k]?.let { label ->
                                val room = 6.dp.toPx() + 4.dp.toPx()
                                val fitsRight = mk.at.x + room + label.size.width <= g.right
                                val x = if (fitsRight) mk.at.x + room else mk.at.x - room - label.size.width
                                drawText(label, topLeft = Offset(x, mk.at.y - label.size.height / 2f))
                            }
                        }
                    }
                    g.nowX?.let { x ->
                        drawLine(
                            colors.text3, Offset(x, 0f), Offset(x, g.height),
                            strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 3.dp.toPx())),
                        )
                    }
                    val axisTop = g.height + AXIS_GAP.toPx()
                    val nowCentre = g.nowX
                    for ((layout, x, hour) in axis) {
                        val clash = nowCentre != null && hour == 12 && kotlin.math.abs(nowCentre - x) < (layout.size.width + nowLayout.size.width)
                        if (clash) continue
                        val left = when (hour) {
                            0 -> 0f
                            24 -> size.width - layout.size.width
                            else -> x - layout.size.width / 2f
                        }
                        drawText(layout, topLeft = Offset(left, axisTop))
                    }
                    if (nowCentre != null) {
                        drawText(nowLayout, topLeft = Offset((nowCentre - nowLayout.size.width / 2f).coerceIn(0f, size.width - nowLayout.size.width), axisTop))
                    }
                }
            },
    )
}

private fun dayLadderSummary(data: DayLadderData, text: TimeChartText): String {
    if (data.sims.isEmpty()) return text.get(R.string.design_chart_kit_day_ladder_none)
    val start = dayStartMillis(data.date, data.zone)
    val end = dayEndMillis(data.date, data.zone)
    val parts = data.sims.map { sim ->
        val known = fitToWindow(sim.spans, start, data.nowMillis.coerceIn(start, end))
            .mapNotNull { (it.state as? SpanState.Known)?.value }
        val dominant = dominantNetworkType(fitToWindow(sim.spans, start, data.nowMillis.coerceIn(start, end)))
        val incidents = sim.marks.size
        val network = if (known.isEmpty() || dominant == null) {
            text.get(R.string.design_chart_kit_day_ladder_no_data)
        } else {
            text.get(R.string.design_chart_kit_day_ladder_mostly, text.network(dominant))
        }
        if (incidents == 0) {
            text.get(R.string.design_chart_kit_day_ladder_sim, sim.title, network)
        } else {
            text.sentences(
                listOf(
                    text.get(R.string.design_chart_kit_day_ladder_sim, sim.title, network),
                    text.plural(R.plurals.design_chart_kit_day_rows_incidents, incidents),
                ),
            )
        }
    }
    return text.sentences(parts)
}
