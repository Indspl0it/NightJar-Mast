package dev.nightjar.mast.ui.design.chart.radio

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.ZoneId

/** A signal metric of the SIM detail screen, with its fixed bar scale and unit. */
enum class SignalMetric(
    @param:StringRes internal val nameRes: Int,
    @param:StringRes internal val unitRes: Int,
    /** Lowest value of the fixed bar scale. A bar at or below it has the minimum height. */
    val scaleMin: Int,
    /** Highest value of the fixed bar scale. A bar at or above it is full height. */
    val scaleMax: Int,
) {
    /** Reference signal received power, -140 to -44 dBm. */
    Rsrp(R.string.design_chart_kit2_metric_rsrp, R.string.design_chart_kit2_unit_dbm, SIGNAL_SCALE_MIN_DBM, SIGNAL_SCALE_MAX_DBM),

    /** Reference signal received quality, -20 to -3 dB. */
    Rsrq(R.string.design_chart_kit2_metric_rsrq, R.string.design_chart_kit2_unit_db, -20, -3),

    /** Signal to interference and noise ratio, -10 to 30 dB. */
    Sinr(R.string.design_chart_kit2_metric_sinr, R.string.design_chart_kit2_unit_db, -10, 30),
}

/** One metric of [SignalHistory]: a reading per minute and the quality word of the latest reading. */
@Immutable
data class SignalMetricSeries(
    val metric: SignalMetric,
    /** One reading per minute, oldest first, same length as [SignalHistoryData.networks]. Null: no reading. */
    val values: List<Int?>,
    /** Quality word of the latest reading, for example "Good". Null: no word is shown. */
    val quality: String? = null,
)

/** Data of [SignalHistory]. */
@Immutable
data class SignalHistoryData(
    /** The metrics, top to bottom (the kit order is RSRP, RSRQ, SINR). A metric the phone does not report is left out. */
    val series: List<SignalMetricSeries>,
    /** Network type of each minute, oldest first. It sets the bar colour in every metric. Null: not reported. */
    val networks: List<ChartNetworkType?>,
    /** Indexes of the minutes in which the phone changed cell. Each draws as a thin `text1` tick. */
    val cellChangeIndexes: List<Int> = emptyList(),
    /** Start of the window, epoch milliseconds. */
    val startMillis: Long,
    /** End of the window (now), epoch milliseconds. After [startMillis]. */
    val endMillis: Long,
    val zone: ZoneId,
) {
    init {
        require(endMillis > startMillis) { "The window must end after it starts" }
        require(series.all { it.values.size == networks.size }) { "Every metric has one reading per minute" }
    }

    /** The bars of [series] in the shape [SignalBars] geometry takes. */
    internal fun barsOf(series: SignalMetricSeries): SignalBarsData = SignalBarsData(
        samples = series.values.mapIndexed { i, v -> SignalBarSample(v, networks.getOrNull(i)) },
        changeIndexes = cellChangeIndexes,
    )
}

/* SIM detail signal geometry of the kit (owner decision 2026-11-30: per-minute bars, variant B). */
private val BARS_HEIGHT = 56.dp
private val HEAD_GAP = 4.dp
private val METRIC_GAP = 12.dp
private val BAR_GAP = 2.dp
private val BAR_MIN_WIDTH = 1.dp
private val BAR_CORNER = 1.5.dp
private val TICK_WIDTH = 1.5.dp
private const val TICK_ALPHA = 0.9f
private val WORD_MIN_WIDTH = 34.dp

/**
 * The signal of the SIM detail screen: for each metric (RSRP, RSRQ, SINR) a head line with the name,
 * the latest value in mono with its unit and the quality word, then one filled bar per minute on the
 * metric's fixed scale, coloured by the network of that minute (older bars dimmer, the latest full),
 * hatched where there is no reading, with a thin `text1` tick at each cell change. One clock axis
 * (start, middle, end) in mono closes the stack. No line plots and no quality bands.
 */
@Composable
fun SignalHistory(data: SignalHistoryData, modifier: Modifier = Modifier, barsHeight: Dp = BARS_HEIGHT) {
    val resources = LocalContext.current.resources
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val locale = remember(resources) { resources.chartLocale() }
    val summary = remember(data, resources) { signalHistorySummary(data, resources, locale) }
    val mono = type.mono
    Column(modifier = modifier.fillMaxWidth().chartSummary(summary)) {
        data.series.forEachIndexed { index, series ->
            val latest = series.values.lastOrNull()
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = if (index == 0) 0.dp else METRIC_GAP),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = resources.getString(series.metric.nameRes),
                    style = type.chartAxis.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = colors.text2,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = buildAnnotatedString {
                        append(latest?.let { signedInt(it, locale) } ?: resources.getString(R.string.design_kit_no_value))
                        withStyle(SpanStyle(fontSize = 11.sp, color = colors.text3, fontWeight = FontWeight.Normal)) {
                            append(" " + resources.getString(series.metric.unitRes))
                        }
                    },
                    style = mono.copy(fontSize = 16.sp, fontWeight = FontWeight.Medium),
                    color = colors.text1,
                )
                Text(
                    text = series.quality.orEmpty(),
                    style = type.chartAxis.copy(fontSize = 12.sp),
                    color = colors.text2,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = WORD_MIN_WIDTH),
                )
            }
            Spacer(
                Modifier
                    .padding(top = HEAD_GAP)
                    .fillMaxWidth()
                    .height(barsHeight)
                    .drawWithCache {
                        val g = signalBarsGeometry(
                            data = data.barsOf(series),
                            width = size.width,
                            height = size.height,
                            gap = BAR_GAP.toPx(),
                            minBarWidth = BAR_MIN_WIDTH.toPx(),
                            scaleMin = series.metric.scaleMin,
                            scaleMax = series.metric.scaleMax,
                        )
                        val corner = CornerRadius(BAR_CORNER.toPx())
                        val tickW = TICK_WIDTH.toPx()
                        val ramp = HashMap<ChartNetworkType?, Color>()
                        fun colourOf(t: ChartNetworkType?): Color =
                            ramp.getOrPut(t) { if (t == null) colors.chartNeutral else colors.networkRampColor(t) }
                        onDrawBehind {
                            for (run in g.unknownRuns) drawUnknownSpan(run, colors.text4, colors.surface2)
                            for (bar in g.bars) {
                                val base = colourOf(bar.network)
                                drawRoundRect(
                                    if (bar.latest) base else base.copy(alpha = SIGNAL_BAR_OLDER_ALPHA),
                                    Offset(bar.rect.left, bar.rect.top),
                                    Size(bar.rect.width, bar.rect.height),
                                    corner,
                                )
                            }
                            for (x in g.changeXs) {
                                drawRoundRect(
                                    colors.text1.copy(alpha = TICK_ALPHA),
                                    Offset(x - tickW / 2f, 0f),
                                    Size(tickW, size.height),
                                    CornerRadius(tickW / 2f),
                                )
                            }
                        }
                    },
            )
        }
        val axisStyle = mono.copy(fontSize = 10.sp, color = colors.text3)
        val mid = data.startMillis + (data.endMillis - data.startMillis) / 2
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = METRIC_GAP),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            for (at in listOf(data.startMillis, mid, data.endMillis)) {
                Text(text = clockLabel(at, data.zone, locale), style = axisStyle)
            }
        }
    }
}

private fun signalHistorySummary(
    data: SignalHistoryData,
    resources: android.content.res.Resources,
    locale: java.util.Locale,
): String {
    val parts = data.series.map { s ->
        val name = resources.getString(s.metric.nameRes)
        val unit = resources.getString(s.metric.unitRes)
        val value = s.values.lastOrNull()?.let { signedInt(it, locale) + " " + unit }
            ?: resources.getString(R.string.design_kit_no_value)
        listOfNotNull(name, value, s.quality).joinToString(" ")
    }
    val head = resources.getString(R.string.design_chart_kit2_signal_summary, data.networks.size, parts.joinToString(", "))
    return if (data.cellChangeIndexes.isEmpty()) {
        head
    } else {
        head + " " + resources.getQuantityString(
            R.plurals.design_chart_kit2_signal_cell_changes,
            data.cellChangeIndexes.size,
            data.cellChangeIndexes.size,
        )
    }
}
