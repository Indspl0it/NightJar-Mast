package dev.nightjar.mast.ui.design.chart.radio

import android.content.res.Resources
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.chart.core.drawChangeTick
import dev.nightjar.mast.ui.design.chart.core.drawUnknownSpan
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Weakest signal on the fixed bar scale, in dBm. A bar for this value has the minimum height. */
const val SIGNAL_SCALE_MIN_DBM: Int = -140

/** Strongest signal on the fixed bar scale, in dBm. A bar for this value is full height. */
const val SIGNAL_SCALE_MAX_DBM: Int = -44

/** Smallest bar height as a share of the chart height, so a very weak signal still shows. */
const val SIGNAL_BAR_MIN_FRACTION: Float = 0.14f

/** Number of one-minute bars in the hour chart of a SIM row. */
const val SIGNAL_BARS_HOUR: Int = 60

/** Share of full opacity of every bar except the latest. */
const val SIGNAL_BAR_OLDER_ALPHA: Float = 0.55f

private val BAR_GAP = 2.dp
private val BAR_MIN_WIDTH = 1.dp
private val BAR_CORNER = 1.5.dp
private val DEFAULT_HEIGHT = 40.dp

/** One minute of the signal history. */
@Immutable
data class SignalBarSample(
    /**
     * The reading in the unit of the chart's scale (dBm on the default scale; dB for RSRQ or SINR on
     * their own scale), or null when the phone gave no reading in this minute.
     */
    val dbm: Int?,
    /** Network type of the cell the phone was on, or null when it did not report one. */
    val network: ChartNetworkType?,
)

/** Data of [SignalBars]. */
@Immutable
data class SignalBarsData(
    /** Samples from the oldest to the latest. The latest sample is the last one. */
    val samples: List<SignalBarSample>,
    /**
     * Indexes of [samples] that carry a tick: NightJar changes on the SIM row (accent tick), cell changes
     * on the SIM detail metrics (`text1` tick). The chart that draws the bars picks the tick colour.
     */
    val changeIndexes: List<Int> = emptyList(),
)

/** One drawn bar, in pixels. */
@Immutable
data class SignalBarPiece(
    val rect: Rect,
    /** Network of the sample that set the bar, or null for an unreported network. */
    val network: ChartNetworkType?,
    /** True for the latest bar. */
    val latest: Boolean,
)

/** Geometry of [SignalBars] for one data set and size. */
@Immutable
data class SignalBarsGeometry(
    val bars: List<SignalBarPiece>,
    /** Runs of minutes with no reading. They draw hatched. */
    val unknownRuns: List<Rect>,
    /** X positions of the NightJar change ticks. */
    val changeXs: List<Float>,
)

/** Bar height as a share of the chart height for [dbm] on the fixed scale. */
fun signalBarFraction(dbm: Int): Float = signalBarFraction(dbm, SIGNAL_SCALE_MIN_DBM, SIGNAL_SCALE_MAX_DBM)

/**
 * Bar height as a share of the chart height for [value] on the fixed scale [scaleMin] to [scaleMax]
 * (for example -20 to -3 dB for RSRQ). Never below [SIGNAL_BAR_MIN_FRACTION], so a weak value still shows.
 */
fun signalBarFraction(value: Int, scaleMin: Int, scaleMax: Int): Float {
    require(scaleMax > scaleMin) { "The scale must run from low to high" }
    val share = (value - scaleMin).toFloat() / (scaleMax - scaleMin)
    return share.coerceIn(SIGNAL_BAR_MIN_FRACTION, 1f)
}

/**
 * Computes the bar geometry once per [data] and size. When the bars would be narrower than
 * [minBarWidth] pixels, neighbouring minutes share one pixel column: the column takes the strongest
 * reading and the network of the latest reading, so a chart never draws more than one bar per column.
 */
fun signalBarsGeometry(
    data: SignalBarsData,
    width: Float,
    height: Float,
    gap: Float,
    minBarWidth: Float,
    scaleMin: Int = SIGNAL_SCALE_MIN_DBM,
    scaleMax: Int = SIGNAL_SCALE_MAX_DBM,
): SignalBarsGeometry {
    val n = data.samples.size
    if (n == 0 || width <= 0f || height <= 0f) return SignalBarsGeometry(emptyList(), emptyList(), emptyList())
    val columns = min(n, max(1, floor((width + gap) / (minBarWidth + gap)).toInt()))
    val barW = ((width - gap * (columns - 1)) / columns).coerceAtLeast(0.5f)
    val bestDbm = arrayOfNulls<Int>(columns)
    val network = arrayOfNulls<ChartNetworkType>(columns)
    for (i in 0 until n) {
        val column = min(columns - 1, (i.toLong() * columns / n).toInt())
        val dbm = data.samples[i].dbm ?: continue
        val best = bestDbm[column]
        if (best == null || dbm > best) bestDbm[column] = dbm
        network[column] = data.samples[i].network
    }
    val latestColumn = columns - 1
    val bars = ArrayList<SignalBarPiece>()
    val unknown = ArrayList<Rect>()
    var runStart = -1
    for (c in 0 until columns) {
        val left = c * (barW + gap)
        val dbm = bestDbm[c]
        if (dbm == null) {
            if (runStart < 0) runStart = c
            continue
        }
        if (runStart >= 0) {
            unknown += Rect(runStart * (barW + gap), 0f, left - gap, height)
            runStart = -1
        }
        val top = height - signalBarFraction(dbm, scaleMin, scaleMax) * height
        bars += SignalBarPiece(Rect(left, top, left + barW, height), network[c], latest = c == latestColumn)
    }
    if (runStart >= 0) unknown += Rect(runStart * (barW + gap), 0f, width, height)
    val ticks = data.changeIndexes.filter { it in 0 until n }.map { index ->
        val column = min(columns - 1, (index.toLong() * columns / n).toInt())
        column * (barW + gap) + barW / 2f
    }.distinct()
    return SignalBarsGeometry(bars, unknown, ticks)
}

/** One sentence for the chart: latest value and the range, or that nothing was read. */
internal fun signalBarsSummary(data: SignalBarsData, resources: Resources): String {
    val readings = data.samples.mapNotNull { it.dbm }
    if (readings.isEmpty()) return resources.getString(R.string.design_chart_kit_signal_bars_none)
    val locale = resources.chartLocale()
    val latest = data.samples.lastOrNull()?.dbm
    val range = resources.getString(
        R.string.design_chart_kit_signal_bars_range,
        signedInt(readings.min(), locale),
        signedInt(readings.max(), locale),
    )
    return if (latest == null) {
        resources.getString(R.string.design_chart_kit_signal_bars_no_latest, data.samples.size, range)
    } else {
        resources.getString(
            R.string.design_chart_kit_signal_bars_latest,
            data.samples.size,
            signedInt(latest, locale),
            range,
        )
    }
}

/**
 * The signal history of a SIM row: one filled bar per minute on the fixed scale from
 * [SIGNAL_SCALE_MIN_DBM] to [SIGNAL_SCALE_MAX_DBM], coloured by the network of that minute. Minutes
 * with no reading are hatched. NightJar changes are accent ticks. The latest bar is full colour, the
 * older bars are dimmer.
 */
@Composable
fun SignalBars(
    data: SignalBarsData,
    modifier: Modifier = Modifier,
    height: Dp = DEFAULT_HEIGHT,
) {
    val resources = LocalContext.current.resources
    val colors = NjMastTheme.colors
    val summary = remember(data, resources) { signalBarsSummary(data, resources) }
    Spacer(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .chartSummary(summary)
            .drawWithCache {
                val geometry = signalBarsGeometry(
                    data = data,
                    width = size.width,
                    height = size.height,
                    gap = BAR_GAP.toPx(),
                    minBarWidth = BAR_MIN_WIDTH.toPx(),
                )
                val corner = CornerRadius(BAR_CORNER.toPx())
                val tint = HashMap<ChartNetworkType?, Color>()
                fun colourOf(type: ChartNetworkType?): Color =
                    tint.getOrPut(type) { if (type == null) colors.chartNeutral else colors.networkRampColor(type) }
                onDrawBehind {
                    for (run in geometry.unknownRuns) drawUnknownSpan(run, colors.text4)
                    for (bar in geometry.bars) {
                        val base = colourOf(bar.network)
                        drawRoundRect(
                            color = if (bar.latest) base else base.copy(alpha = SIGNAL_BAR_OLDER_ALPHA),
                            topLeft = Offset(bar.rect.left, bar.rect.top),
                            size = Size(bar.rect.width, bar.rect.height),
                            cornerRadius = corner,
                        )
                    }
                    for (x in geometry.changeXs) drawChangeTick(x, 0f, size.height, colors.primary)
                }
            },
    )
}
