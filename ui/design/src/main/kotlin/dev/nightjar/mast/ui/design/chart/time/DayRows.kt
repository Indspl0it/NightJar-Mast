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
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalLayoutDirection
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawChangeTick
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.max

/** One incident on a day row. A filled dot is a threat, a ring is suspicious. */
@Immutable
data class DayRowMark(val atMillis: Long, val level: ChartMarkLevel)

/** One day of the [DayRows] chart. */
@Immutable
data class DayRow(
    /** The local day. */
    val date: LocalDate,
    /** Short label at the start of the row, for example "Mon 30". */
    val label: String,
    /** One list of network spans per SIM, top to bottom. Time that no span covers draws as not watching. */
    val lanes: List<List<ChartSpan<ChartNetworkType>>>,
    /** Incidents on this day. */
    val marks: List<DayRowMark> = emptyList(),
    /** Times when NightJar changed a setting. They draw as accent ticks. */
    val changes: List<Long> = emptyList(),
    /** True for the day the user selected. Its label is stronger. */
    val selected: Boolean = false,
    /** Time up to which the day has been observed. Later time draws as an empty track. Null: the whole day. */
    val observedUntilMillis: Long? = null,
    /** One list per lane (SIM) of time ranges, in epoch milliseconds, without encryption. The bar draws dashed there. */
    val notEncrypted: List<List<LongRange>> = emptyList(),
    /** True for a day before the app was on this phone. The row draws an empty track that says so. */
    val notInstalled: Boolean = false,
)

/** Data of [DayRows]. */
@Immutable
data class DayRowsData(
    /** Time zone of the rows. A day with a daylight saving change keeps its true length. */
    val zone: ZoneId,
    /** Rows from top to bottom. */
    val rows: List<DayRow>,
)

/** Pixel sizes that the row layout needs. */
@Immutable
data class DayRowsMetrics(
    val width: Float,
    val labelWidth: Float,
    val laneHeight: Float,
    val laneGap: Float,
    val rowGap: Float,
    val markRadius: Float,
    val minPiece: Float,
)

/** One lane of one row, as pixel pieces. */
@Immutable
data class DayRowLaneGeometry(
    val top: Float,
    val fills: List<Pair<Rect, ChartNetworkType>>,
    val hatch: List<Rect>,
    /** Time without encryption, drawn dashed over the fills. */
    val notEncrypted: List<Rect> = emptyList(),
)

/** One row, as pixels. */
@Immutable
data class DayRowGeometry(
    val top: Float,
    val height: Float,
    val track: Rect,
    val laterToday: Rect?,
    val lanes: List<DayRowLaneGeometry>,
    val marks: List<Pair<Offset, ChartMarkLevel>>,
    val changeXs: List<Float>,
)

/** The whole chart, as pixels. */
@Immutable
data class DayRowsGeometry(val rows: List<DayRowGeometry>, val height: Float, val left: Float, val right: Float)

/** Height of a row: its lanes, or the room of an incident mark when that is taller. */
fun dayRowHeight(laneCount: Int, m: DayRowsMetrics): Float {
    val lanes = max(1, laneCount)
    val stack = lanes * m.laneHeight + (lanes - 1) * m.laneGap
    return max(stack, m.markRadius * 2f)
}

/**
 * Computes the pixel geometry once per [data] and size. Lanes merge to at most one piece per pixel
 * column, so a day with thousands of spans draws as fast as an empty one. A piece narrower than
 * [DayRowsMetrics.minPiece] that is not unknown widens about its centre, so a one-minute drop stays visible.
 */
fun dayRowsGeometry(data: DayRowsData, m: DayRowsMetrics, rtl: Boolean): DayRowsGeometry {
    val left = if (rtl) 0f else m.labelWidth
    val right = if (rtl) m.width - m.labelWidth else m.width
    var y = 0f
    val out = ArrayList<DayRowGeometry>(data.rows.size)
    for (row in data.rows) {
        val start = dayStartMillis(row.date, data.zone)
        val end = dayEndMillis(row.date, data.zone)
        val scale = timeAxis(start, end, left, right, rtl)
        val height = dayRowHeight(row.lanes.size, m)
        val stack = row.lanes.size.coerceAtLeast(1) * m.laneHeight + (row.lanes.size.coerceAtLeast(1) - 1) * m.laneGap
        val stackTop = y + (height - stack) / 2f
        val observedEnd = row.observedUntilMillis?.coerceIn(start, end) ?: end
        val lanes = row.lanes.mapIndexed { i, spans ->
            val top = stackTop + i * (m.laneHeight + m.laneGap)
            val fitted = fitToWindow(spans, start, observedEnd)
            val fills = ArrayList<Pair<Rect, ChartNetworkType>>()
            val hatch = ArrayList<Rect>()
            for (piece in mergeToPixelColumns(fitted, scale)) {
                val rect = Rect(piece.left, top, piece.right, top + m.laneHeight)
                when (val state = piece.state) {
                    is SpanState.Known -> fills += atLeastWide(rect, m.minPiece, left, right) to state.value
                    SpanState.Unknown -> hatch += rect
                }
            }
            // Short drops to 3G or 2G draw on top of the merged lane, so a busy column does not hide them.
            for (run in widenedRuns(fitted, scale, m.minPiece, left, right) { it.isOlder() }) {
                val type = (run.state as SpanState.Known).value
                fills += Rect(run.left, top, run.right, top + m.laneHeight) to type
            }
            val plain = notEncryptedRects(
                row.notEncrypted.getOrNull(i).orEmpty(), start, observedEnd, scale,
                top, top + m.laneHeight, m.minPiece, left, right,
            )
            DayRowLaneGeometry(top, fills, hatch, plain)
        }
        val trackRect = Rect(left, stackTop, right, stackTop + stack)
        val later = if (observedEnd < end) {
            val x = scale.map(observedEnd)
            Rect(minOf(x, if (rtl) left else right), stackTop, maxOf(x, if (rtl) left else right), stackTop + stack)
        } else {
            null
        }
        val marks = row.marks.filter { it.atMillis in start until end }
            .map { Offset(scale.map(it.atMillis), y + height / 2f) to it.level }
        val changes = row.changes.filter { it in start until end }.map { scale.map(it) }
        out += DayRowGeometry(y, height, trackRect, later, lanes, marks, changes)
        y += height + m.rowGap
    }
    val total = if (out.isEmpty()) 0f else y - m.rowGap
    return DayRowsGeometry(out, total, left, right)
}

private val LANE_HEIGHT_ONE = 10.dp
private val LANE_HEIGHT_TWO = 6.dp
private val LANE_GAP = 2.dp
private val ROW_GAP = 6.dp
private val LABEL_MIN = 40.dp
private val AXIS_GAP = 6.dp
private val MIN_PIECE = 3.dp
private val LANE_CORNER = 3.dp
private val SELECT_OUTSET = 2.dp
private val SELECT_CORNER = 4.dp
private val DASH_ON = 4.dp
private val DASH_OFF = 3.dp

/** The five axis ticks of a day: 00, 06, 12, 18 and 24. */
internal fun dayRowsAxisHours(): List<Int> = listOf(0, 6, 12, 18, 24)

/**
 * One row per day: one thin bar per SIM in the network colour, hatched for time NightJar was not
 * watching, an incident as a filled dot or ring in the chart mark colour and a NightJar change as an
 * accent tick. The axis shows 00, 12 and 24. Used for the last 7 days (two bars per row) and for the
 * Status screen (one bar per row).
 */
@Composable
fun DayRows(data: DayRowsData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val summary = remember(data, text) { dayRowsSummary(data, text) }
    val notInstalledLabel = text.get(R.string.design_chart_kit_not_installed)
    val levels = remember(data) { data.rows.flatMap { r -> r.marks.map { it.level } } }
    val marks = rememberIncidentMarkColors(levels, colors.bg)
    val laneH = if ((data.rows.maxOfOrNull { it.lanes.size } ?: 1) > 1) LANE_HEIGHT_TWO else LANE_HEIGHT_ONE
    val axisHeight = remember(measurer, type, density) { measurer.measure("00", type.chartAxis).size.height }
    val labelWidth = remember(data, measurer, type, density) {
        val widest = data.rows.maxOfOrNull { measurer.measure(it.label, type.sub).size.width } ?: 0
        max(with(density) { LABEL_MIN.roundToPx() }, widest + with(density) { 8.dp.roundToPx() })
    }
    val rowHeight = with(density) {
        dayRowHeight(
            data.rows.maxOfOrNull { it.lanes.size } ?: 1,
            DayRowsMetrics(0f, 0f, laneH.toPx(), LANE_GAP.toPx(), 0f, 5.dp.toPx(), 0f),
        ).toDp()
    }
    val rows = data.rows.size
    val chartHeight: Dp = if (rows == 0) 0.dp else {
        rowHeight * rows + ROW_GAP * (rows - 1) + AXIS_GAP + with(density) { axisHeight.toDp() }
    }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(chartHeight)
            .chartSummary(summary)
            .drawWithCache {
                val metrics = DayRowsMetrics(
                    width = size.width,
                    labelWidth = labelWidth.toFloat(),
                    laneHeight = laneH.toPx(),
                    laneGap = LANE_GAP.toPx(),
                    rowGap = ROW_GAP.toPx(),
                    markRadius = 5.dp.toPx(),
                    minPiece = MIN_PIECE.toPx(),
                )
                val geometry = dayRowsGeometry(data, metrics, rtl)
                val labels = data.rows.map {
                    measurer.measure(it.label, type.sub.copy(color = if (it.selected) colors.text1 else colors.text3))
                }
                val axis = dayRowsAxisHours().map { h ->
                    val layout = measurer.measure("%02d".format(h), type.chartAxis.copy(color = colors.text4))
                    val frac = h / 24f
                    val x = geometry.left + (geometry.right - geometry.left) * (if (rtl) 1f - frac else frac)
                    layout to x
                }
                val notInstalledText = measurer.measure(notInstalledLabel, type.chartAxis.copy(color = colors.text4))
                val corner = CornerRadius(LANE_CORNER.toPx())
                val dashOn = DASH_ON.toPx()
                val dashOff = DASH_OFF.toPx()
                val rampColours = HashMap<ChartNetworkType, Color>()
                onDrawBehind {
                    data.rows.forEachIndexed { i, row ->
                        val g = geometry.rows[i]
                        val label = labels[i]
                        val labelX = if (rtl) size.width - label.size.width else 0f
                        drawText(label, topLeft = Offset(labelX, g.top + (g.height - label.size.height) / 2f))
                        if (row.notInstalled) {
                            val box = Rect(geometry.left, g.top, geometry.right, g.top + g.height)
                            drawRoundRect(colors.surface2, box.topLeft, box.size, CornerRadius(LANE_CORNER.toPx()))
                            drawText(
                                notInstalledText,
                                topLeft = Offset(box.center.x - notInstalledText.size.width / 2f, box.center.y - notInstalledText.size.height / 2f),
                            )
                            return@forEachIndexed
                        }
                        for (lane in g.lanes) {
                            // One rounded track per lane; the runs inside it are square.
                            val track = Path().apply {
                                addRoundRect(
                                    RoundRect(
                                        Rect(geometry.left, lane.top, geometry.right, lane.top + metrics.laneHeight),
                                        corner,
                                    ),
                                )
                            }
                            clipPath(track) {
                                drawRect(
                                    colors.surface2,
                                    Offset(geometry.left, lane.top),
                                    Size(geometry.right - geometry.left, metrics.laneHeight),
                                )
                                for (rect in lane.hatch) drawUnknownSpan(rect, colors.text4)
                                for ((rect, type1) in lane.fills) {
                                    drawRect(
                                        rampColours.getOrPut(type1) { colors.networkRampColor(type1) },
                                        Offset(rect.left, rect.top),
                                        Size(rect.width, rect.height),
                                    )
                                }
                                for (rect in lane.notEncrypted) drawNotEncrypted(rect, colors.surface2, dashOn, dashOff)
                            }
                        }
                        if (row.selected) {
                            val out = SELECT_OUTSET.toPx()
                            drawRoundRect(
                                colors.text2,
                                Offset(geometry.left - out, g.track.top - out),
                                Size(geometry.right - geometry.left + 2 * out, g.track.height + 2 * out),
                                CornerRadius(SELECT_CORNER.toPx()),
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        }
                        g.laterToday?.let { drawRect(colors.surface1, Offset(it.left, it.top), Size(it.width, it.height)) }
                        for (x in g.changeXs) drawChangeTick(x, g.top, g.top + g.height, colors.primary)
                        for ((centre, level) in g.marks) drawIncidentMark(centre, level, marks)
                    }
                    val axisTop = geometry.height + AXIS_GAP.toPx()
                    for ((layout, x) in axis) {
                        val left = (x - layout.size.width / 2f).coerceIn(0f, size.width - layout.size.width)
                        drawText(layout, topLeft = Offset(left, axisTop))
                    }
                }
            },
    )
}

private fun dayRowsSummary(data: DayRowsData, text: TimeChartText): String {
    if (data.rows.isEmpty()) return text.get(R.string.design_chart_kit_day_rows_none)
    val incidents = data.rows.sumOf { it.marks.size }
    val first = data.rows.first().label
    val last = data.rows.last().label
    val base = text.plural(R.plurals.design_chart_kit_day_rows_summary, data.rows.size, first, last)
    return if (incidents == 0) {
        text.sentences(listOf(base, text.get(R.string.design_chart_kit_day_rows_no_incidents)))
    } else {
        text.sentences(listOf(base, text.plural(R.plurals.design_chart_kit_day_rows_incidents, incidents)))
    }
}
