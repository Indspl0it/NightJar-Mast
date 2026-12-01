package dev.nightjar.mast.ui.design.chart.radio

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** One cell in [NeighbourRows]: the serving cell or a neighbour. */
@Immutable
data class NeighbourRow(
    /** Short name, for example "PCI 211". */
    val name: String,
    /** Signal level in dBm, or null when the phone did not read one. */
    val dbm: Int?,
    /** Network type of the cell, for the bar colour. Null: a neutral colour. */
    val network: ChartNetworkType?,
    val serving: Boolean = false,
)

/** Data of [NeighbourRows]. */
@Immutable
data class NeighbourRowsData(
    /** The serving cell first, then the neighbours, strongest first. */
    val rows: List<NeighbourRow>,
    /** The line under the rows, for example "Serving cell first. Bars use -140 to -44 dBm.". */
    val note: String,
)

/** One bar of [NeighbourRows] in pixels, relative to the row. */
@Immutable
data class NeighbourBarGeometry(val trackLeft: Float, val trackWidth: Float, val fillWidth: Float?)

/** Bar width share on the fixed scale [SIGNAL_SCALE_MIN_DBM] to [SIGNAL_SCALE_MAX_DBM]. Weaker than the scale is 0, stronger is 1. */
fun neighbourFraction(dbm: Int): Float =
    ((dbm - SIGNAL_SCALE_MIN_DBM).toFloat() / (SIGNAL_SCALE_MAX_DBM - SIGNAL_SCALE_MIN_DBM)).coerceIn(0f, 1f)

/**
 * Lays out one row: the name column of [nameWidth], the track in the middle and the value column of
 * [valueWidth] at the end. The fill of an unknown level is null. A level with a reading never draws
 * narrower than [minFill], so a very weak cell still shows.
 */
fun neighbourBarGeometry(
    row: NeighbourRow,
    width: Float,
    nameWidth: Float,
    valueWidth: Float,
    gap: Float,
    minFill: Float,
    rtl: Boolean,
): NeighbourBarGeometry {
    val trackW = (width - nameWidth - valueWidth - 2f * gap).coerceAtLeast(0f)
    val left = if (rtl) valueWidth + gap else nameWidth + gap
    val fill = row.dbm?.let { max(minFill, trackW * neighbourFraction(it)).coerceAtMost(trackW) }
    return NeighbourBarGeometry(left, trackW, fill)
}

private fun max(a: Float, b: Float) = if (a > b) a else b

private val NAME_WIDTH = 74.dp
private val VALUE_WIDTH = 50.dp
private val ROW_HEIGHT = 28.dp
private val TRACK_HEIGHT = 8.dp
private val GAP = 8.dp
private const val NEIGHBOUR_ALPHA = 0.5f

/**
 * The serving cell and its neighbours, as in the SIM detail screen: rows of 28 dp with a 74 dp name, a
 * track of 8 dp and a 50 dp value, both in mono 12 sp (the serving cell in the strong colour). The bar is
 * in the network colour, at half strength for the neighbours, on the fixed scale from -140 to -44 dBm.
 * An unknown level is a hatched track. There is no chip, no divider and no comparison line.
 */
@Composable
fun NeighbourRows(data: NeighbourRowsData, modifier: Modifier = Modifier) {
    val resources = LocalContext.current.resources
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val locale = remember(resources) { resources.chartLocale() }
    val summary = remember(data, resources) {
        val serving = data.rows.firstOrNull { it.serving }
        val strongest = data.rows.filter { !it.serving }.mapNotNull { it.dbm }.maxOrNull()
        if (data.rows.isEmpty()) {
            resources.getString(R.string.design_chart_kit2_neighbours_none)
        } else {
            val neighbours = data.rows.size - (if (serving != null) 1 else 0)
            resources.getQuantityString(
                R.plurals.design_chart_kit2_neighbours_summary,
                neighbours,
                neighbours,
                strongest?.let { signedInt(it, locale) } ?: resources.getString(R.string.design_kit_no_value),
            )
        }
    }
    Column(modifier = modifier) {
        val rowsH = ROW_HEIGHT * data.rows.size
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(rowsH)
                .chartSummary(summary)
                .drawWithCache {
                    val nameW = NAME_WIDTH.toPx()
                    val valueW = VALUE_WIDTH.toPx()
                    val rowH = ROW_HEIGHT.toPx()
                    val trackH = TRACK_HEIGHT.toPx()
                    val corner = CornerRadius(trackH / 2f)
                    val ramp = HashMap<ChartNetworkType?, Color>()
                    fun colour(t: ChartNetworkType?) = ramp.getOrPut(t) { if (t == null) colors.chartNeutral else colors.networkRampColor(t) }
                    val mono = type.mono.copy(fontSize = 12.sp, lineHeight = 16.sp)
                    val laid = data.rows.map { r ->
                        val style = mono.copy(color = if (r.serving) colors.text1 else colors.text2, fontWeight = if (r.serving) FontWeight.SemiBold else null)
                        measurer.measure(r.name, style) to measurer.measure(r.dbm?.let { signedInt(it, locale) } ?: "–", style)
                    }
                    onDrawBehind {
                        data.rows.forEachIndexed { i, row ->
                            val top = i * rowH
                            val g = neighbourBarGeometry(row, size.width, nameW, valueW, GAP.toPx(), trackH, rtl)
                            val (name, value) = laid[i]
                            val ty = top + (rowH - name.size.height) / 2f
                            drawText(name, topLeft = Offset(if (rtl) size.width - name.size.width else 0f, ty))
                            drawText(value, topLeft = Offset(if (rtl) 0f else size.width - value.size.width, ty))
                            val y = top + (rowH - trackH) / 2f
                            drawRoundRect(colors.surface2, Offset(g.trackLeft, y), Size(g.trackWidth, trackH), corner)
                            val fill = g.fillWidth
                            if (fill == null) {
                                drawUnknownSpan(androidx.compose.ui.geometry.Rect(g.trackLeft, y, g.trackLeft + g.trackWidth, y + trackH), colors.text4)
                            } else {
                                val c = colour(row.network)
                                val left = if (rtl) g.trackLeft + g.trackWidth - fill else g.trackLeft
                                drawRoundRect(if (row.serving) c else c.copy(alpha = NEIGHBOUR_ALPHA), Offset(left, y), Size(fill, trackH), corner)
                            }
                        }
                    }
                },
        )
        Text(
            text = data.note,
            style = type.rowSub,
            color = colors.text3,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
