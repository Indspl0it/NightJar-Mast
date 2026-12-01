package dev.nightjar.mast.ui.design.chart.incident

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
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.time.rememberTimeChartText
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Who sends a message. */
enum class SequenceDirection {
    /** The phone sends it to the cell: the arrow points to the cell. */
    PhoneToCell,

    /** The cell sends it to the phone: the arrow points to the phone. */
    CellToPhone,
}

/** One message of a [MessageSequence]. */
@Immutable
data class SequenceEntry(
    /** Clock time with seconds, for example "14:01:09". */
    val time: String,
    val direction: SequenceDirection,
    /** Message name, for example "Ciphering mode command". */
    val name: String,
    /** True for the message that the incident is about. It draws strong with a boxed name. */
    val flagged: Boolean = false,
)

/** One party of a [MessageSequence]: a title and a sub line. */
@Immutable
data class SequenceParty(val title: String, val sub: String)

/** Data of [MessageSequence]. */
@Immutable
data class SequenceChartData(
    val phone: SequenceParty,
    val cell: SequenceParty,
    val messages: List<SequenceEntry>,
)

/** Pixel sizes of the sequence layout. */
@Immutable
data class SequenceMetrics(
    val width: Float,
    val timeColumn: Float,
    val headHeight: Float,
    val rowPitch: Float,
    val phoneHeadWidth: Float,
    val cellHeadWidth: Float,
)

/** One arrow in pixels. */
@Immutable
data class SequenceArrow(val fromX: Float, val toX: Float, val y: Float, val rowTop: Float, val flagged: Boolean)

/** The sequence in pixels. */
@Immutable
data class SequenceGeometry(
    val phoneX: Float,
    val cellX: Float,
    val arrows: List<SequenceArrow>,
    val height: Float,
)

/**
 * Places the two lifelines and one arrow per message. The phone lifeline sits at a third of the room
 * right of the time column, the cell lifeline at two thirds, so the name of a message fits between them.
 * Each row is [SequenceMetrics.rowPitch] tall and its arrow sits 25 dp under the row top.
 */
fun messageSequenceGeometry(data: SequenceChartData, m: SequenceMetrics, arrowDrop: Float): SequenceGeometry {
    val room = m.width - m.timeColumn
    val phoneX = m.timeColumn + room * 0.2f
    val cellX = m.timeColumn + room * 0.8f
    val arrows = data.messages.mapIndexed { i, msg ->
        val rowTop = m.headHeight + i * m.rowPitch
        val (from, to) = if (msg.direction == SequenceDirection.PhoneToCell) phoneX to cellX else cellX to phoneX
        SequenceArrow(from, to, rowTop + arrowDrop, rowTop, msg.flagged)
    }
    return SequenceGeometry(phoneX, cellX, arrows, m.headHeight + data.messages.size * m.rowPitch + 6f)
}

private val TIME_COLUMN = 56.dp
private val HEAD_HEIGHT = 34.dp
private val ROW_PITCH = 36.dp
private val ARROW_DROP = 25.dp

/**
 * The message exchange between the phone and the cell, as in the technical incident screen: two heads
 * (a box with a thin border, a 11.5 sp title and a mono sub line), dashed lifelines, one arrow per message
 * with its mono time at the left, and the flagged message strong with a boxed name. Rows are 36 dp apart.
 */
@Composable
fun MessageSequence(data: SequenceChartData, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val summary = remember(data, text) {
        text.plural(R.plurals.design_chart_kit2_sequence_summary, data.messages.size, data.phone.title, data.cell.title)
    }
    val flagged = data.messages.count { it.flagged }
    val height = with(density) { HEAD_HEIGHT + ROW_PITCH * data.messages.size + 6.dp }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(if (flagged == 0) summary else text.sentences(listOf(summary, data.messages.first { it.flagged }.name)))
            .drawWithCache {
                val m = SequenceMetrics(
                    size.width, TIME_COLUMN.toPx(), HEAD_HEIGHT.toPx(), ROW_PITCH.toPx(),
                    72.dp.toPx(), 80.dp.toPx(),
                )
                val g = messageSequenceGeometry(data, m, ARROW_DROP.toPx())
                fun style(sp: Float, colour: androidx.compose.ui.graphics.Color, weight: FontWeight? = null, mono: Boolean = false): TextStyle =
                    (if (mono) type.mono else type.chartAxis).copy(fontSize = sp.sp, lineHeight = (sp + 2f).sp, color = colour, fontWeight = weight)
                val phoneTitle = measurer.measure(data.phone.title, style(11.5f, colors.text1, FontWeight.SemiBold))
                val phoneSub = measurer.measure(data.phone.sub, style(10f, colors.text3, mono = true))
                val cellTitle = measurer.measure(data.cell.title, style(11.5f, colors.text1, FontWeight.SemiBold))
                val cellSub = measurer.measure(data.cell.sub, style(10f, colors.text3, mono = true))
                val rows = data.messages.map { msg ->
                    val strong = msg.flagged
                    Triple(
                        measurer.measure(msg.time, style(10f, if (strong) colors.text1 else colors.text3, if (strong) FontWeight.SemiBold else null, mono = true)),
                        measurer.measure(msg.name, style(10.5f, if (strong) colors.text1 else colors.text2, if (strong) FontWeight.Bold else null)),
                        msg,
                    )
                }
                val lifeDash = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
                onDrawBehind {
                    for ((cx, w, title, sub) in listOf(
                        HeadSpec(g.phoneX, m.phoneHeadWidth, phoneTitle, phoneSub),
                        HeadSpec(g.cellX, m.cellHeadWidth, cellTitle, cellSub),
                    )) {
                        drawRoundRect(colors.surface2, Offset(cx - w / 2f, 0f), Size(w, m.headHeight), CornerRadius(3.dp.toPx()))
                        drawRoundRect(
                            colors.line, Offset(cx - w / 2f, 0f), Size(w, m.headHeight), CornerRadius(3.dp.toPx()),
                            style = Stroke(1.dp.toPx()),
                        )
                        drawText(title, topLeft = Offset(cx - title.size.width / 2f, 3.dp.toPx()))
                        drawText(sub, topLeft = Offset(cx - sub.size.width / 2f, 3.dp.toPx() + title.size.height))
                        drawLine(colors.text4, Offset(cx, m.headHeight), Offset(cx, g.height), strokeWidth = 1.dp.toPx(), pathEffect = lifeDash)
                    }
                    rows.forEachIndexed { i, (timeLayout, nameLayout, msg) ->
                        val a = g.arrows[i]
                        val colour = if (msg.flagged) colors.text1 else colors.text3
                        drawText(timeLayout, topLeft = Offset(0f, a.y - timeLayout.size.height / 2f))
                        val dir = if (a.toX > a.fromX) 1f else -1f
                        val width = if (msg.flagged) 2.4.dp.toPx() else 1.2.dp.toPx()
                        drawLine(colour, Offset(a.fromX, a.y), Offset(a.toX - dir * 6.dp.toPx(), a.y), strokeWidth = width)
                        val head = Path().apply {
                            moveTo(a.toX, a.y)
                            lineTo(a.toX - dir * 7.dp.toPx(), a.y - 4.dp.toPx())
                            lineTo(a.toX - dir * 7.dp.toPx(), a.y + 4.dp.toPx())
                            close()
                        }
                        drawPath(head, colour)
                        val mid = (g.phoneX + g.cellX) / 2f
                        if (msg.flagged) {
                            val boxW = nameLayout.size.width + 18.dp.toPx()
                            drawRoundRect(colors.bg, Offset(mid - boxW / 2f, a.rowTop + 2.dp.toPx()), Size(boxW, 17.dp.toPx()), CornerRadius(2.dp.toPx()))
                            drawRoundRect(
                                colors.text2, Offset(mid - boxW / 2f, a.rowTop + 2.dp.toPx()), Size(boxW, 17.dp.toPx()), CornerRadius(2.dp.toPx()),
                                style = Stroke(1.2.dp.toPx()),
                            )
                        }
                        drawText(nameLayout, topLeft = Offset(mid - nameLayout.size.width / 2f, a.rowTop + 2.dp.toPx() + (17.dp.toPx() - nameLayout.size.height) / 2f))
                    }
                }
            },
    )
}

private data class HeadSpec(
    val centre: Float,
    val width: Float,
    val title: androidx.compose.ui.text.TextLayoutResult,
    val sub: androidx.compose.ui.text.TextLayoutResult,
)
