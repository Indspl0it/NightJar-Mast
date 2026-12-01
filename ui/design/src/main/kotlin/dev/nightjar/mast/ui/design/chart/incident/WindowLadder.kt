package dev.nightjar.mast.ui.design.chart.incident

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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.IncidentMarkSize
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.chart.time.LADDER_LEVELS
import dev.nightjar.mast.ui.design.chart.time.fitToWindow
import dev.nightjar.mast.ui.design.chart.time.mergeToPixelColumns
import dev.nightjar.mast.ui.design.chart.time.rememberTimeChartText
import dev.nightjar.mast.ui.design.chart.time.splitByRanges
import dev.nightjar.mast.ui.design.chart.time.timeAxis
import dev.nightjar.mast.ui.design.chart.time.snapToPixelColumn
import dev.nightjar.mast.ui.design.chart.time.widenedRuns
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min

/** The one NightJar change on a [WindowLadder]: an accent line with a label beside it. */
@Immutable
data class WindowChange(val atMillis: Long, val label: String)

/** The one incident mark on a [WindowLadder]. */
@Immutable
data class WindowMark(val atMillis: Long, val level: ChartMarkLevel)

/** Data of [WindowLadder]. */
@Immutable
data class WindowLadderData(
    val startMillis: Long,
    val endMillis: Long,
    val zone: ZoneId,
    /** Network type spans of the window. Time that no span covers draws hatched. */
    val spans: List<ChartSpan<ChartNetworkType>>,
    /** Time ranges in which traffic was not encrypted. The ladder line draws dashed there. */
    val notEncrypted: List<LongRange> = emptyList(),
    val change: WindowChange? = null,
    val mark: WindowMark? = null,
) {
    init {
        require(endMillis > startMillis) { "The window must end after it starts" }
    }
}

/** Pixel sizes of the window ladder. */
@Immutable
data class WindowLadderMetrics(
    val width: Float,
    val labelColumn: Float,
    val top: Float,
    val rowPitch: Float,
    /** Smallest width in pixels of a short drop to 3G or 2G, so a few seconds stay visible. */
    val minPiece: Float = 3f,
)

/** The window ladder in pixels. */
@Immutable
data class WindowLadderGeometry(
    val left: Float,
    val right: Float,
    val rows: List<Pair<ChartNetworkType, Float>>,
    val segments: List<WindowSegment>,
    val risers: List<Triple<Float, Float, Float>>,
    val hatch: List<Rect>,
    val tickXs: List<Float>,
    val changeX: Float?,
    val markAt: Offset?,
    val bottom: Float,
)

/** One horizontal piece of the line. */
@Immutable
data class WindowSegment(val x1: Float, val x2: Float, val y: Float, val type: ChartNetworkType, val dashed: Boolean)

/** Number of time guides, evenly spaced from the start to the end of the window. */
const val WINDOW_LADDER_TICKS: Int = 5

/** Computes the ladder geometry once per [data] and size. Time runs left to right in every layout direction. */
fun windowLadderGeometry(data: WindowLadderData, m: WindowLadderMetrics): WindowLadderGeometry {
    val left = m.labelColumn
    val right = m.width
    val scale = timeAxis(data.startMillis, data.endMillis, left, right, rtl = false)
    val rows = LADDER_LEVELS.mapIndexed { i, t -> t to m.top + m.rowPitch * (i + 0.5f) }
    fun rowY(t: ChartNetworkType) = rows.first { it.first == t }.second
    val bottom = m.top + m.rowPitch * LADDER_LEVELS.size
    val fitted = fitToWindow(data.spans, data.startMillis, data.endMillis)
    val dashRanges = data.notEncrypted.map { r ->
        val a = scale.mapClamped(r.first)
        val b = scale.mapClamped(r.last)
        snapToPixelColumn(min(a, b))..snapToPixelColumn(max(a, b))
    }
    val segments = ArrayList<WindowSegment>()
    val risers = ArrayList<Triple<Float, Float, Float>>()
    val hatch = ArrayList<Rect>()
    var previous: ChartNetworkType? = null
    for (piece in mergeToPixelColumns(fitted, scale)) {
        when (val state = piece.state) {
            is SpanState.Known -> {
                val y = rowY(state.value)
                for ((a, b, dashed) in splitByRanges(piece.left, piece.right, dashRanges)) {
                    segments += WindowSegment(a, b, y, state.value, dashed)
                }
                val p = previous
                if (p != null && p != state.value) risers += Triple(piece.left, rowY(p), y)
                previous = state.value
            }
            SpanState.Unknown -> {
                hatch += Rect(piece.left, m.top, piece.right, bottom)
                previous = null
            }
        }
    }
    for (run in widenedRuns(fitted, scale, m.minPiece, left, right) { it == ChartNetworkType.TwoG || it == ChartNetworkType.ThreeG }) {
        val t = (run.state as SpanState.Known).value
        // A widened run is a few pixels wide; it draws dashed as a whole when its time touches a not-encrypted range.
        val dashed = dashRanges.any { it.start <= run.right && it.endInclusive >= run.left }
        segments += WindowSegment(run.left, run.right, rowY(t), t, dashed)
    }
    val ticks = List(WINDOW_LADDER_TICKS) { i -> left + (right - left) * i / (WINDOW_LADDER_TICKS - 1) }
    fun yAt(at: Long): Float {
        val span = fitted.firstOrNull { at >= it.startMillis && at < it.endMillis }
        val known = (span?.state as? SpanState.Known)?.value
        return if (known != null) rowY(known) else (m.top + bottom) / 2f
    }
    val markAt = data.mark?.takeIf { it.atMillis in data.startMillis..data.endMillis }
        ?.let { Offset(scale.map(it.atMillis), yAt(it.atMillis)) }
    val changeX = data.change?.takeIf { it.atMillis in data.startMillis..data.endMillis }?.let { scale.map(it.atMillis) }
    return WindowLadderGeometry(left, right, rows, segments, risers, hatch, ticks, changeX, markAt, bottom)
}

private val LABEL_COLUMN = 26.dp
private val ROW_PITCH = 20.dp
private val TOP = 4.dp
private val AXIS_GAP = 6.dp

/**
 * The network ladder around an incident, as in the incident detail screens: four fixed rows (5G to 2G)
 * with mono labels, a guide on each row and five time guides, a 3.5 dp step line in the network colour
 * (dashed 7 on, 4 off where traffic was not encrypted), quiet risers between the rows, one accent line
 * for the NightJar change with its label, and the incident as a mark of radius 5.5. The time axis is mono.
 * There is no separate encryption strip.
 */
@Composable
fun WindowLadder(data: WindowLadderData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val marks = rememberIncidentMarkColors(listOf(data.mark?.level), colors.bg)
    val summary = remember(data, text) { windowLadderSummary(data, text) }
    val mono: (Color, FontWeight?) -> TextStyle = { c, w ->
        type.mono.copy(fontSize = 10.sp, lineHeight = 12.sp, color = c, fontWeight = w)
    }
    val axisH = remember(measurer, type) { measurer.measure("00:00", mono(colors.text3, null)).size.height }
    val height = with(density) { TOP + ROW_PITCH * LADDER_LEVELS.size + AXIS_GAP + axisH.toDp() }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .drawWithCache {
                val m = WindowLadderMetrics(size.width, LABEL_COLUMN.toPx(), TOP.toPx(), ROW_PITCH.toPx(), 3.dp.toPx())
                val g = windowLadderGeometry(data, m)
                val rowLabels = LADDER_LEVELS.associateWith { measurer.measure(text.network(it), mono(colors.text3, null)) }
                val axis = List(WINDOW_LADDER_TICKS) { i ->
                    val at = data.startMillis + (data.endMillis - data.startMillis) * i / (WINDOW_LADDER_TICKS - 1)
                    measurer.measure(text.clock(at, data.zone), mono(colors.text3, null))
                }
                val changeLabel = data.change?.let {
                    measurer.measure(it.label, type.chartAxis.copy(fontSize = 10.sp, lineHeight = 12.sp, color = colors.text2))
                }
                val dash = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 4.dp.toPx()))
                val stroke = 3.5.dp.toPx()
                val ramp = HashMap<ChartNetworkType, Color>()
                fun colour(t: ChartNetworkType) = ramp.getOrPut(t) { colors.networkRampColor(t) }
                onDrawBehind {
                    for (x in g.tickXs) drawLine(colors.line, Offset(x, m.top), Offset(x, g.bottom), strokeWidth = 1.dp.toPx())
                    for ((t, y) in g.rows) {
                        val l = rowLabels.getValue(t)
                        drawText(l, topLeft = Offset(0f, y - l.size.height / 2f))
                        drawLine(colors.line, Offset(g.left, y), Offset(g.right, y), strokeWidth = 1.dp.toPx())
                    }
                    for (r in g.hatch) drawUnknownSpan(r, colors.text4)
                    for ((x, y1, y2) in g.risers) drawLine(colors.text4, Offset(x, y1), Offset(x, y2), strokeWidth = 1.dp.toPx())
                    for (s in g.segments) {
                        drawLine(
                            colour(s.type), Offset(s.x1, s.y), Offset(s.x2, s.y), strokeWidth = stroke,
                            cap = if (s.dashed) StrokeCap.Butt else StrokeCap.Round,
                            pathEffect = if (s.dashed) dash else null,
                        )
                    }
                    g.changeX?.let { x ->
                        drawLine(colors.primary, Offset(x, m.top), Offset(x, g.bottom), strokeWidth = 1.5.dp.toPx())
                        changeLabel?.let {
                            val room = 6.dp.toPx()
                            val fits = x + room + it.size.width <= g.right
                            drawText(it, topLeft = Offset(if (fits) x + room else x - room - it.size.width, m.top + 2.dp.toPx()))
                        }
                    }
                    g.markAt?.let { drawIncidentMark(it, data.mark!!.level, marks, IncidentMarkSize(dotRadiusDp = 5.5f, ringRadiusDp = 4.6f, haloDp = 2f)) }
                    val y = g.bottom + AXIS_GAP.toPx()
                    axis.forEachIndexed { i, l ->
                        val x = g.tickXs[i]
                        val left = when (i) {
                            0 -> x
                            WINDOW_LADDER_TICKS - 1 -> x - l.size.width
                            else -> x - l.size.width / 2f
                        }
                        drawText(l, topLeft = Offset(left, y))
                    }
                }
            },
    )
}

private fun windowLadderSummary(
    data: WindowLadderData,
    text: dev.nightjar.mast.ui.design.chart.time.TimeChartText,
): String {
    val from = text.clock(data.startMillis, data.zone)
    val to = text.clock(data.endMillis, data.zone)
    val base = text.get(R.string.design_chart_kit2_window_ladder, from, to)
    val extra = listOfNotNull(
        data.change?.let { text.get(R.string.design_chart_kit2_window_change, it.label, text.clock(it.atMillis, data.zone)) },
        data.mark?.let { text.get(R.string.design_chart_kit2_window_mark, text.clock(it.atMillis, data.zone)) },
        if (data.notEncrypted.isNotEmpty()) text.get(R.string.design_chart_kit2_window_not_encrypted) else null,
    )
    return text.sentences(listOf(base) + extra)
}
