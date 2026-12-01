package dev.nightjar.mast.ui.design.chart.time

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipPath
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.max
import kotlin.math.roundToInt

/** Time on each network type, in milliseconds, plus time with no data. The colour key of a range reads from it. */
@Immutable
data class NetworkShare(
    val millis: Map<ChartNetworkType, Long>,
    val unknownMillis: Long = 0L,
) {
    init {
        require(millis.values.all { it >= 0L } && unknownMillis >= 0L) { "Time must not be negative" }
    }

    /** All time, known and unknown. */
    val totalMillis: Long get() = millis.values.sum() + unknownMillis

    /** Time with a known network type. */
    val knownMillis: Long get() = millis.values.sum()
}

/** One whole-percent entry of the colour key. [percent] is null for "under 1%". */
@Immutable
data class ShareEntry(val type: ChartNetworkType, val percent: Int?, val lessThanOne: Boolean)

private val KEY_ORDER = listOf(
    ChartNetworkType.FiveG, ChartNetworkType.FourG, ChartNetworkType.ThreeG, ChartNetworkType.TwoG,
)

/**
 * The key entries of [share]: the network types with time, best network first, each with its share of
 * all time (known and not watching) as a whole percent, so the key and its "Not monitored" entry add up
 * to the whole range. A type with time but under half a percent reads "<1%". Types with no time are
 * left out.
 */
fun shareEntries(share: NetworkShare): List<ShareEntry> {
    val total = share.totalMillis
    if (share.knownMillis <= 0L || total <= 0L) return emptyList()
    return KEY_ORDER.mapNotNull { type ->
        val ms = share.millis[type] ?: 0L
        if (ms <= 0L) return@mapNotNull null
        val (percent, under) = wholePercent(ms, total)
        ShareEntry(type, percent, under)
    }
}

/** The "Not monitored" entry of the key: share of all time with no data. Null when every moment has data. */
@Immutable
data class NotWatchingEntry(val percent: Int?, val lessThanOne: Boolean)

/** The [NotWatchingEntry] of [share], or null when it has no time without data. */
fun notWatchingEntry(share: NetworkShare): NotWatchingEntry? {
    val total = share.totalMillis
    if (share.unknownMillis <= 0L || total <= 0L) return null
    val (percent, under) = wholePercent(share.unknownMillis, total)
    return NotWatchingEntry(percent, under)
}

/** Whole percent of [part] in [total], or (null, true) when it rounds below 1. */
private fun wholePercent(part: Long, total: Long): Pair<Int?, Boolean> {
    val percent = (part.toDouble() * 100.0 / total).roundToInt()
    return if (percent < 1) null to true else percent to false
}

/** A part of a share bar: [key] is the network type, or null for time with no data. */
@Immutable
data class SharePart(val key: ChartNetworkType?, val x1: Float, val x2: Float)

/**
 * Splits [width] pixels over [share]: best network first, no-data time last. A part with time never
 * draws narrower than [minPiece]; the others give up the room, so the parts always fill [width] exactly.
 */
fun shareParts(share: NetworkShare, width: Float, minPiece: Float): List<SharePart> {
    val total = share.totalMillis
    if (total <= 0L || width <= 0f) return emptyList()
    val items = ArrayList<Pair<ChartNetworkType?, Long>>()
    for (type in KEY_ORDER) {
        val ms = share.millis[type] ?: 0L
        if (ms > 0L) items += type to ms
    }
    if (share.unknownMillis > 0L) items += null to share.unknownMillis
    val widths = items.map { (_, ms) -> (ms.toDouble() / total * width).toFloat() }.toMutableList()
    val minimum = minOf(minPiece, width / items.size)
    var short = 0f
    val flexible = ArrayList<Int>()
    for (i in widths.indices) {
        if (widths[i] < minimum) {
            short += minimum - widths[i]
            widths[i] = minimum
        } else {
            flexible += i
        }
    }
    if (short > 0f && flexible.isNotEmpty()) {
        val room = flexible.sumOf { widths[it].toDouble() }.toFloat()
        val scale = max(0f, (room - short) / room)
        for (i in flexible) widths[i] = widths[i] * scale
    }
    val out = ArrayList<SharePart>(items.size)
    var x = 0f
    for (i in items.indices) {
        val x2 = if (i == items.lastIndex) width else x + widths[i]
        out += SharePart(items[i].first, x, x2)
        x = x2
    }
    return out
}

/* Share key geometry of the kit (`.share`): 10 dp dot, 6 dp to the label, 16 dp between entries. */
private val KEY_DOT = 10.dp
private val KEY_SWATCH_CORNER = 3.dp
private val KEY_DOT_GAP = 6.dp
private val KEY_ENTRY_GAP = 16.dp
private val KEY_LINE_GAP = 6.dp

/**
 * The colour key of a range: per network type with time, a dot in the network colour, the type in
 * `text2` and its share of the range in `text3` tabular figures ("5G 52%"). Time with no data adds a
 * last "Not monitored" entry with a hatched swatch. The key is also the time share, so the chart needs
 * no other legend for the network colours.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NetworkShareKey(share: NetworkShare, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val entries = remember(share) { shareEntries(share) }
    val notWatching = remember(share) { notWatchingEntry(share) }
    val summary = remember(entries, notWatching, text) { shareSummary(entries, notWatching, text) }
    FlowRow(
        modifier = modifier.chartSummary(summary),
        horizontalArrangement = Arrangement.spacedBy(KEY_ENTRY_GAP),
        verticalArrangement = Arrangement.spacedBy(KEY_LINE_GAP),
    ) {
        for (entry in entries) {
            val colour = colors.networkRampColor(entry.type)
            KeyEntry(
                swatch = { Canvas(Modifier.size(KEY_DOT)) { drawCircle(colour) } },
                label = text.network(entry.type),
                value = percentText(entry.percent, entry.lessThanOne, text),
            )
        }
        if (notWatching != null) {
            KeyEntry(
                swatch = {
                    Canvas(Modifier.size(KEY_DOT)) {
                        val corner = CornerRadius(KEY_SWATCH_CORNER.toPx())
                        val clip = androidx.compose.ui.graphics.Path().apply {
                            addRoundRect(androidx.compose.ui.geometry.RoundRect(Rect(Offset.Zero, size), corner))
                        }
                        clipPath(clip) {
                            drawUnknownSpan(Rect(Offset.Zero, size), colors.text4, colors.surface2)
                        }
                    }
                },
                label = text.get(R.string.design_chart_kit_share_not_watching),
                value = percentText(notWatching.percent, notWatching.lessThanOne, text),
            )
        }
    }
}

@Composable
private fun KeyEntry(swatch: @Composable () -> Unit, label: String, value: String) {
    val colors = NjMastTheme.colors
    val style = NjMastTheme.type.sub
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(KEY_DOT_GAP)) {
        swatch()
        Text(
            text = androidx.compose.ui.text.buildAnnotatedString {
                append(label)
                append(' ')
                pushStyle(androidx.compose.ui.text.SpanStyle(color = colors.text3, fontFeatureSettings = "tnum"))
                append(value)
                pop()
            },
            style = style,
            color = colors.text2,
        )
    }
}

internal fun shareText(entry: ShareEntry, text: TimeChartText): String =
    percentText(entry.percent, entry.lessThanOne, text)

private fun percentText(percent: Int?, lessThanOne: Boolean, text: TimeChartText): String =
    if (lessThanOne) text.get(R.string.design_chart_kit_share_under_one) else text.get(R.string.design_chart_kit_share_percent, percent ?: 0)

private fun shareSummary(entries: List<ShareEntry>, notWatching: NotWatchingEntry?, text: TimeChartText): String {
    if (entries.isEmpty() && notWatching == null) return text.get(R.string.design_chart_kit_share_none)
    val parts = entries.map { text.network(it.type) + " " + shareText(it, text) } +
        listOfNotNull(
            notWatching?.let {
                text.get(R.string.design_chart_kit_share_not_watching) + " " + percentText(it.percent, it.lessThanOne, text)
            },
        )
    return text.get(R.string.design_chart_kit_share_summary, text.list(parts))
}

private val SHARE_BAR_HEIGHT = 10.dp
private val SHARE_BAR_GAP = 2.dp
private val SHARE_BAR_CORNER = 3.dp
private val SHARE_MIN_PIECE = 3.dp

/**
 * The share of time on each network as one horizontal bar: parts in the network colours, best network
 * first, no-data time hatched at the end. A part with time is never narrower than 3 dp. The bar is
 * the same data as [NetworkShareKey]; put the key above or under it.
 */
@Composable
fun NetworkShareBar(share: NetworkShare, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val summary = remember(share, text) { shareSummary(shareEntries(share), notWatchingEntry(share), text) }
    androidx.compose.foundation.layout.Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(SHARE_BAR_HEIGHT)
            .chartSummary(summary)
            .drawWithCache {
                val gap = SHARE_BAR_GAP.toPx()
                val parts = shareParts(share, size.width, SHARE_MIN_PIECE.toPx())
                val corner = CornerRadius(SHARE_BAR_CORNER.toPx())
                val ramp = HashMap<ChartNetworkType, Color>()
                onDrawBehind {
                    for (part in parts) {
                        val a = if (rtl) size.width - part.x2 else part.x1
                        val b = if (rtl) size.width - part.x1 else part.x2
                        val left = a + if (a > 0f) gap / 2f else 0f
                        val right = b - if (b < size.width) gap / 2f else 0f
                        if (right <= left) continue
                        val key = part.key
                        if (key == null) {
                            drawUnknownSpan(Rect(left, 0f, right, size.height), colors.text4, colors.surface2)
                        } else {
                            drawRoundRect(
                                ramp.getOrPut(key) { colors.networkRampColor(key) },
                                Offset(left, 0f), Size(right - left, size.height), corner,
                            )
                        }
                    }
                }
            },
    )
}

private val SIM_NAME_WIDTH = 64.dp
private val SIM_PERCENT_WIDTH = 72.dp
private val SIM_ROW_GAP = 10.dp

/**
 * One SIM line of a range summary: the SIM name over the carrier, the [NetworkShareBar] of its time, and
 * the main network with its share ("5G 84 %"). The colour key sits once above all SIM lines.
 */
@Composable
fun SimShareRow(title: String, carrier: String?, share: NetworkShare, modifier: Modifier = Modifier) {
    val text = rememberTimeChartText()
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val main = remember(share) { shareEntries(share).maxByOrNull { it.percent ?: 0 } }
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SIM_ROW_GAP),
    ) {
        Column(Modifier.width(SIM_NAME_WIDTH)) {
            Text(text = title, style = type.rowTitle, color = colors.text1)
            if (!carrier.isNullOrBlank()) Text(text = carrier, style = type.sub, color = colors.text3, maxLines = 1)
        }
        NetworkShareBar(share, Modifier.weight(1f))
        Text(
            text = main?.let { text.network(it.type) + " " + shareText(it, text) }.orEmpty(),
            style = type.sub,
            color = colors.text2,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.width(SIM_PERCENT_WIDTH),
        )
    }
}
