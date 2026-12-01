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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.gestures.detectTapGestures
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.SpanState
import dev.nightjar.mast.ui.design.chart.core.ChartSpan
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawIncidentMark
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.WeekFields

/** One day of the [MonthCalendar]. */
@Immutable
data class CalendarDay(
    val date: LocalDate,
    /** One list of network spans per SIM, top to bottom. They draw in time order as that SIM's mini strip. */
    val sims: List<List<ChartSpan<ChartNetworkType>>>,
    /** Worst incident level of the day, or null for none. A threat is a dot, suspicious is a ring. */
    val incident: ChartMarkLevel? = null,
    /** One list per SIM of time ranges, in epoch milliseconds, without encryption. The strip draws dashed there. */
    val notEncrypted: List<List<LongRange>> = emptyList(),
)

/** Data of [MonthCalendar]. */
@Immutable
data class MonthCalendarData(
    val month: YearMonth,
    /** Time zone of the days. */
    val zone: ZoneId,
    /** Days that have data. A day of the month that is not listed draws as a tile with its number only. */
    val days: List<CalendarDay>,
    /** The selected day, or null. It draws as the tonal tile. */
    val selected: LocalDate? = null,
    /** Today, or null when today is outside the shown month. It draws as the tonal tile. */
    val today: LocalDate? = null,
)

/** The place of one day in the grid: [row] and [column] count from 0. */
@Immutable
data class CalendarCell(val date: LocalDate, val row: Int, val column: Int)

/**
 * Places every day of [month] in a grid of 7 columns that starts on [firstDayOfWeek]. Row 0 is the
 * first week, so a month needs 4 to 6 rows.
 */
fun monthGrid(month: YearMonth, firstDayOfWeek: DayOfWeek): List<CalendarCell> {
    val offset = Math.floorMod(month.atDay(1).dayOfWeek.value - firstDayOfWeek.value, 7)
    return (1..month.lengthOfMonth()).map { day ->
        val index = offset + day - 1
        CalendarCell(month.atDay(day), index / 7, index % 7)
    }
}

/** Number of grid rows for [month]. */
fun monthRows(month: YearMonth, firstDayOfWeek: DayOfWeek): Int =
    (monthGrid(month, firstDayOfWeek).last().row) + 1

/** Pixel sizes of the calendar layout. */
@Immutable
data class CalendarMetrics(
    val width: Float,
    val headerHeight: Float,
    val cellHeight: Float,
    val columnGap: Float,
    val rowGap: Float,
    val stripHeight: Float,
    val stripGap: Float,
    /** Space left and right of the strips inside a tile. */
    val stripSide: Float,
    /** Space under the last strip. */
    val stripBottom: Float,
    val minPiece: Float,
)

/** One mini strip piece: [type] is null for time with no data. */
@Immutable
data class CalendarPiece(val rect: Rect, val type: ChartNetworkType?)

/** One day tile, in pixels. */
@Immutable
data class CalendarCellGeometry(
    val date: LocalDate,
    val cell: Rect,
    /** The strip tracks, one per SIM. */
    val tracks: List<Rect>,
    /** The pieces of each strip, in time order. */
    val strips: List<List<CalendarPiece>>,
    /** Time without encryption of each strip, drawn dashed over the pieces. */
    val notEncrypted: List<List<Rect>> = emptyList(),
)

/** Computes the calendar geometry once per [data] and size. The strips follow the time of day, left to right. */
fun monthCalendarGeometry(
    data: MonthCalendarData,
    m: CalendarMetrics,
    firstDayOfWeek: DayOfWeek,
    rtl: Boolean,
    simCount: Int,
): List<CalendarCellGeometry> {
    val columnW = (m.width - 6f * m.columnGap) / 7f
    val byDate = data.days.associateBy { it.date }
    return monthGrid(data.month, firstDayOfWeek).map { c ->
        val col = if (rtl) 6 - c.column else c.column
        val left = col * (columnW + m.columnGap)
        val top = m.headerHeight + c.row * (m.cellHeight + m.rowGap)
        val rect = Rect(left, top, left + columnW, top + m.cellHeight)
        val inner = columnW - 2f * m.stripSide
        val day = byDate[c.date]
        val start = dayStartMillis(c.date, data.zone)
        val end = dayEndMillis(c.date, data.zone)
        val scale = timeAxis(start, end, 0f, inner, rtl = false)
        val tracks = ArrayList<Rect>()
        val strips = ArrayList<List<CalendarPiece>>()
        val plain = ArrayList<List<Rect>>()
        for (s in 0 until simCount) {
            val y = top + m.cellHeight - m.stripBottom - (simCount - s) * m.stripHeight - (simCount - 1 - s) * m.stripGap
            val x0 = left + m.stripSide
            tracks += Rect(x0, y, x0 + inner, y + m.stripHeight)
            plain += notEncryptedRects(
                day?.notEncrypted?.getOrNull(s).orEmpty(), start, end, scale,
                y, y + m.stripHeight, m.minPiece, 0f, inner,
            ).map { it.translate(x0, 0f) }
            val spans = day?.sims?.getOrNull(s)
            strips += if (spans == null) {
                emptyList()
            } else {
                // Pixel columns end on whole pixels; the last column must not draw past the track edge.
                mergeToPixelColumns(fitToWindow(spans, start, end), scale).mapNotNull { p ->
                    val l = p.left.coerceIn(0f, inner)
                    val r = p.right.coerceIn(0f, inner)
                    if (r <= l) {
                        null
                    } else {
                        CalendarPiece(Rect(x0 + l, y, x0 + r, y + m.stripHeight), (p.state as? SpanState.Known)?.value)
                    }
                }
            }
        }
        CalendarCellGeometry(c.date, rect, tracks, strips, plain)
    }
}

/** The date at pixel [position], or null. Used for taps. */
fun calendarDateAt(geometry: List<CalendarCellGeometry>, position: Offset): LocalDate? =
    geometry.firstOrNull { it.cell.contains(position) }?.date

private val CELL_HEIGHT = 54.dp
private val COLUMN_GAP = 4.dp
private val ROW_GAP = 4.dp
private val STRIP_HEIGHT = 4.dp
private val STRIP_GAP = 2.dp
private val STRIP_SIDE = 6.dp
private val STRIP_BOTTOM = 8.dp
private val MIN_PIECE = 1.dp
private val CELL_CORNER = 12.dp
private val HEADER_GAP = 8.dp
private val NUMBER_TOP = 7.dp
private val DASH_ON = 3.dp
private val DASH_OFF = 2.dp

private fun calendarMetrics(
    width: Float,
    density: androidx.compose.ui.unit.Density,
    headerHeight: Int,
): CalendarMetrics = with(density) {
    CalendarMetrics(
        width = width,
        headerHeight = headerHeight + HEADER_GAP.toPx(),
        cellHeight = CELL_HEIGHT.toPx(),
        columnGap = COLUMN_GAP.toPx(),
        rowGap = ROW_GAP.toPx(),
        stripHeight = STRIP_HEIGHT.toPx(),
        stripGap = STRIP_GAP.toPx(),
        stripSide = STRIP_SIDE.toPx(),
        stripBottom = STRIP_BOTTOM.toPx(),
        minPiece = MIN_PIECE.toPx(),
    )
}

/**
 * The 30-day calendar of the Timeline: a weekday header and one tile of 54 dp per day. A tile shows the
 * day number (13 sp), two mini strips of 4 dp (one per SIM, the networks in the order of the day, time
 * with no data hatched) and an incident mark at the top right. Today and the selected day are the tonal
 * tile with the number in the accent colour, a day with an incident has a stronger number. Tap a day to
 * select it.
 */
@Composable
fun MonthCalendar(
    data: MonthCalendarData,
    modifier: Modifier = Modifier,
    onDayClick: ((LocalDate) -> Unit)? = null,
) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val firstDay = remember(text.locale) { WeekFields.of(text.locale).firstDayOfWeek }
    val simCount = remember(data) { (data.days.maxOfOrNull { it.sims.size } ?: 1).coerceAtLeast(1) }
    val summary = remember(data, text) { calendarSummary(data, text) }
    val marks = rememberIncidentMarkColors(data.days.map { it.incident }, colors.surface2)
    val headerHeight = remember(measurer, type) { measurer.measure("M", type.chartAxis).size.height }
    val rows = remember(data, firstDay) { monthRows(data.month, firstDay) }
    val height = with(density) {
        val m = calendarMetrics(0f, density, headerHeight)
        (m.headerHeight + rows * m.cellHeight + (rows - 1) * m.rowGap).toDp()
    }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .pointerInput(onDayClick, data) {
                if (onDayClick != null) {
                    detectTapGestures { offset ->
                        val m = calendarMetrics(size.width.toFloat(), this, headerHeight)
                        val date = calendarDateAt(monthCalendarGeometry(data, m, firstDay, rtl, simCount), offset)
                        if (date != null) onDayClick(date)
                    }
                }
            }
            .drawWithCache {
                val metrics = calendarMetrics(size.width, this, headerHeight)
                val geometry = monthCalendarGeometry(data, metrics, firstDay, rtl, simCount)
                val byDate = data.days.associateBy { it.date }
                val numbers = geometry.associate { g ->
                    val tonal = g.date == data.today || g.date == data.selected
                    val incident = byDate[g.date]?.incident != null
                    val style = when {
                        tonal -> type.sub.copy(color = colors.primary, fontWeight = FontWeight.Medium)
                        incident -> type.sub.copy(color = colors.text1, fontWeight = FontWeight.Medium)
                        else -> type.sub.copy(color = colors.text2)
                    }
                    g.date to measurer.measure(g.date.dayOfMonth.toString(), style)
                }
                val weekdays = (0 until 7).map { i ->
                    measurer.measure(
                        firstDay.plus(i.toLong()).getDisplayName(java.time.format.TextStyle.NARROW, text.locale),
                        type.chartAxis.copy(color = colors.text3),
                    ) to i
                }
                val columnW = (size.width - 6f * metrics.columnGap) / 7f
                val corner = CornerRadius(CELL_CORNER.toPx())
                val trackCorner = CornerRadius(2.dp.toPx())
                val colours = HashMap<ChartNetworkType, Color>()
                val numberTop = NUMBER_TOP.toPx()
                val dashOn = DASH_ON.toPx()
                val dashOff = DASH_OFF.toPx()
                onDrawBehind {
                    for ((layout, i) in weekdays) {
                        val col = if (rtl) 6 - i else i
                        val x = col * (columnW + metrics.columnGap) + (columnW - layout.size.width) / 2f
                        drawText(layout, topLeft = Offset(x, 0f))
                    }
                    for (g in geometry) {
                        val tonal = g.date == data.today || g.date == data.selected
                        drawRoundRect(
                            if (tonal) colors.primaryContainer else colors.surface2,
                            g.cell.topLeft, Size(g.cell.width, g.cell.height), corner,
                        )
                        val number = numbers.getValue(g.date)
                        val numberX = if (rtl) g.cell.right - STRIP_SIDE.toPx() - number.size.width else g.cell.left + STRIP_SIDE.toPx()
                        drawText(number, topLeft = Offset(numberX, g.cell.top + numberTop))
                        g.tracks.forEachIndexed { s, track ->
                            val pieces = g.strips[s]
                            if (pieces.isEmpty()) return@forEachIndexed
                            val path = Path().apply { addRoundRect(RoundRect(track, trackCorner)) }
                            drawRoundRect(colors.surface3, track.topLeft, Size(track.width, track.height), trackCorner)
                            clipPath(path) {
                                for (piece in pieces) {
                                    val key = piece.type
                                    if (key == null) {
                                        drawUnknownSpan(piece.rect, colors.text4)
                                    } else {
                                        drawRect(
                                            colours.getOrPut(key) { colors.networkRampColor(key) },
                                            piece.rect.topLeft, Size(piece.rect.width, piece.rect.height),
                                        )
                                    }
                                }
                                val cellColour = if (tonal) colors.primaryContainer else colors.surface2
                                for (rect in g.notEncrypted.getOrNull(s).orEmpty()) {
                                    drawNotEncrypted(rect, cellColour, dashOn, dashOff)
                                }
                            }
                        }
                        val level = byDate[g.date]?.incident
                        if (level != null) {
                            val x = if (rtl) g.cell.left + STRIP_SIDE.toPx() else g.cell.right - STRIP_SIDE.toPx()
                            drawIncidentMark(Offset(x, g.cell.top + numberTop + number.size.height / 2f), level, marks)
                        }
                    }
                }
            },
    )
}

private fun calendarSummary(data: MonthCalendarData, text: TimeChartText): String {
    if (data.days.isEmpty()) return text.get(R.string.design_chart_kit_calendar_none)
    val incidents = data.days.count { it.incident != null }
    val first = text.dayAndMonth(data.days.minOf { it.date })
    val last = text.dayAndMonth(data.days.maxOf { it.date })
    val base = text.get(R.string.design_chart_kit_calendar_summary, data.days.size, first, last)
    return if (incidents == 0) {
        text.sentences(listOf(base, text.get(R.string.design_chart_kit_day_rows_no_incidents)))
    } else {
        val list = text.list(data.days.filter { it.incident != null }.take(MAX_LIST_ITEMS)) { text.dayAndMonth(it.date) }
        text.sentences(listOf(base, text.plural(R.plurals.design_chart_kit_calendar_incidents, incidents, list)))
    }
}
