package dev.nightjar.mast.ui.design.chart.radio

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.max
import kotlin.math.min

/** One carrier of [CarrierBar]. */
@Immutable
data class Carrier(
    /** Band name, for example "n78". */
    val band: String,
    /** Bandwidth in MHz. Above 0. */
    val mhz: Int,
    /** True for the primary carrier. It draws in full colour, the others at half strength. */
    val primary: Boolean,
    /** Network type of the carrier, for the colour. Null: a neutral colour. */
    val network: ChartNetworkType?,
) {
    init {
        require(mhz > 0) { "A carrier has a bandwidth" }
    }
}

/** One segment in pixels, from [x1] to [x2]. */
@Immutable
data class CarrierSegment(val x1: Float, val x2: Float)

/**
 * Splits [width] pixels over [carriers] by bandwidth, with [gap] between segments. Every segment is at least
 * [minWidth] wide, so a 5 MHz carrier next to a 100 MHz one still shows. The segments end exactly at [width].
 */
fun carrierSegments(carriers: List<Carrier>, width: Float, gap: Float, minWidth: Float): List<CarrierSegment> {
    if (carriers.isEmpty() || width <= 0f) return emptyList()
    val n = carriers.size
    val room = (width - gap * (n - 1)).coerceAtLeast(0f)
    val total = carriers.sumOf { it.mhz }.toFloat()
    val floor = min(minWidth, room / n)
    val widths = carriers.map { room * it.mhz / total }.toMutableList()
    var short = 0f
    val flexible = ArrayList<Int>()
    for (i in widths.indices) {
        if (widths[i] < floor) {
            short += floor - widths[i]
            widths[i] = floor
        } else {
            flexible += i
        }
    }
    if (short > 0f && flexible.isNotEmpty()) {
        val spare = flexible.sumOf { widths[it].toDouble() }.toFloat()
        val scale = max(0f, (spare - short) / spare)
        for (i in flexible) widths[i] = widths[i] * scale
    }
    val out = ArrayList<CarrierSegment>(n)
    var x = 0f
    for (i in 0 until n) {
        val x2 = if (i == n - 1) width else x + widths[i]
        out += CarrierSegment(x, x2)
        x = x2 + gap
    }
    return out
}

private val BAR_HEIGHT = 26.dp
private val SEGMENT_GAP = 3.dp
private val SEGMENT_CORNER = 6.dp
private val MIN_SEGMENT = 8.dp
private val CAPTION_GAP = 8.dp
private val CAPTION_SPACING = 16.dp
private const val SECONDARY_ALPHA = 0.5f

/**
 * Carrier aggregation, as in the SIM detail screen: one bar of 26 dp whose segments are as wide as the
 * bandwidth of each carrier (3 dp apart, corner 6 dp). The primary carrier is in full colour, the others at
 * half strength. Under the bar each carrier has a caption: the band in mono, then its bandwidth and, for the
 * primary carrier, the word "primary". The captions spread over the width (two carriers: one at each end,
 * as in the kit) and wrap to a new line when they do not fit, so three or more carriers never overlap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CarrierBar(carriers: List<Carrier>, modifier: Modifier = Modifier) {
    val resources = LocalContext.current.resources
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val summary = remember(carriers, resources) {
        if (carriers.isEmpty()) {
            resources.getString(R.string.design_chart_kit2_carriers_none)
        } else {
            resources.getQuantityString(R.plurals.design_chart_kit2_carriers_summary, carriers.size, carriers.size, carriers.sumOf { it.mhz })
        }
    }
    val primaryWord = resources.getString(R.string.design_chart_kit2_carrier_primary)
    val captions = remember(carriers, resources, colors, type) {
        carriers.map { c ->
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.Medium, color = colors.text1, fontFamily = type.mono.fontFamily)) {
                    append(c.band)
                }
                withStyle(SpanStyle(color = colors.text2)) {
                    append(" · " + resources.getString(R.string.design_chart_kit2_carrier_mhz, c.mhz))
                    if (c.primary) append(" · $primaryWord")
                }
            }
        }
    }
    Column(modifier = modifier.fillMaxWidth().chartSummary(summary)) {
        Spacer(
            Modifier
                .fillMaxWidth()
                .height(BAR_HEIGHT)
                .drawWithCache {
                    val segments = carrierSegments(carriers, size.width, SEGMENT_GAP.toPx(), MIN_SEGMENT.toPx())
                    val corner = CornerRadius(SEGMENT_CORNER.toPx())
                    val ramp = HashMap<ChartNetworkType?, Color>()
                    fun colour(t: ChartNetworkType?) =
                        ramp.getOrPut(t) { if (t == null) colors.chartNeutral else colors.networkRampColor(t) }
                    onDrawBehind {
                        carriers.forEachIndexed { i, c ->
                            val s = segments[i]
                            val x1 = if (rtl) size.width - s.x2 else s.x1
                            val base = colour(c.network)
                            drawRoundRect(
                                if (c.primary) base else base.copy(alpha = SECONDARY_ALPHA),
                                Offset(x1, 0f), Size(s.x2 - s.x1, size.height), corner,
                            )
                        }
                    }
                },
        )
        if (captions.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth().padding(top = CAPTION_GAP),
                horizontalArrangement = if (captions.size == 1) Arrangement.Start else Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                captions.forEachIndexed { i, caption ->
                    Text(
                        text = caption,
                        style = type.rowSub.copy(fontSize = 12.sp),
                        modifier = if (i < captions.lastIndex) Modifier.padding(end = CAPTION_SPACING) else Modifier,
                    )
                }
            }
        }
    }
}
