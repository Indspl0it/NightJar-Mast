package dev.nightjar.mast.ui.design.component.verdict

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.decorativeChart
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.netTypeLabelRes
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Word for the signal level of a SIM. Show it next to the dBm value. */
enum class SignalQuality(@StringRes internal val wordRes: Int) {
    Good(R.string.design_verdict_signal_good),
    Fair(R.string.design_verdict_signal_fair),
    Poor(R.string.design_verdict_signal_poor),
}

/** Weakest level, in dBm, that still reads Good. */
internal const val GOOD_FROM_DBM: Int = -90

/** Weakest level, in dBm, that still reads Fair. Below it the level reads Poor. */
internal const val FAIR_FROM_DBM: Int = -105

/** Weakest and strongest value of the fixed bar scale, in dBm. A bar never rescales with the data. */
internal const val SCALE_MIN_DBM: Int = -140
internal const val SCALE_MAX_DBM: Int = -44

/** The word for [dbm]. At or above -90 dBm is Good, down to -105 dBm is Fair, below that is Poor. */
fun signalQualityOf(dbm: Int): SignalQuality = when {
    dbm >= GOOD_FROM_DBM -> SignalQuality.Good
    dbm >= FAIR_FROM_DBM -> SignalQuality.Fair
    else -> SignalQuality.Poor
}

/** Height of a bar as a fraction of the chart, from the fixed -140 to -44 dBm scale. */
internal fun barFraction(dbm: Int): Float =
    ((dbm - SCALE_MIN_DBM).toFloat() / (SCALE_MAX_DBM - SCALE_MIN_DBM)).coerceIn(0f, 1f)

/**
 * One bar of the 60-minute chart: the level in dBm (null for no reading, drawn as a gap) and the
 * network type of that sample, which sets the bar colour. A null network draws the neutral colour.
 */
@Immutable
data class SimBar(val dbm: Int?, val network: ChartNetworkType?)

/* SIM row geometry: 14 dp padding, 92 dp value column, 16 dp gap, 44 dp chart, 2 dp bar gaps. */
private val ROW_PAD_H = 16.dp
private val ROW_PAD_V = 14.dp
private val VALUE_GAP = 16.dp
private val CHART_HEIGHT = 44.dp
private val BAR_GAP = 1.dp
private val META_ICON = 16.dp
private const val STALE_ALPHA = 0.5f

/**
 * One SIM on the status screen (frozen language §5), content only. Put rows in an
 * `NjGroupedList` so they get the grouped shape and the 2 dp gaps; there is no link line.
 *
 * - Top line: "SIM 1 · Operator" and the network chip.
 * - Middle: the big signal value (28 sp) with "dBm · Good" under it on the left, and on the right a
 *   60-minute filled bar chart on a fixed -140 to -44 dBm scale. Each bar takes the colour of the
 *   network of its sample. A "60 min" and "now" caption sits under the chart.
 * - Meta line: a lock icon with the encryption words, then any [meta] items (cell id, trust word).
 * - With [stale] the value and chart are dimmed and [staleLabel] ("Last values 14:02") replaces the
 *   quality word, for the Starting state. No value shows a dash.
 *
 * Encryption uses icon and words only. A null [netType] shows the neutral "Unknown" chip.
 *
 * @param sim slot number, 1 for SIM 1. Below 1 means unknown: the row shows "SIM".
 * @param dbm the latest level, or null when not read.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SimRow(
    sim: Int,
    operator: String?,
    netType: ChartNetworkType?,
    dbm: Int?,
    bars: List<SimBar>,
    encryption: Encryption,
    modifier: Modifier = Modifier,
    meta: List<String> = emptyList(),
    stale: Boolean = false,
    staleLabel: String? = null,
    chartSummary: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val carrier = operator?.trim()?.takeIf { it.isNotEmpty() }
    val knownSlot = sim >= 1
    val name = when {
        !knownSlot && carrier == null -> stringResource(R.string.design_verdict_sim_unknown)
        !knownSlot -> stringResource(R.string.design_verdict_sim_unknown_operator, carrier.orEmpty())
        carrier == null -> stringResource(R.string.design_verdict_sim, sim)
        else -> stringResource(R.string.design_verdict_sim_operator, sim, carrier)
    }
    val simSpoken = when {
        !knownSlot && carrier == null -> stringResource(R.string.design_verdict_sim_unknown)
        !knownSlot -> stringResource(R.string.design_verdict_sim_unknown_operator_cd, carrier.orEmpty())
        carrier == null -> stringResource(R.string.design_verdict_sim, sim)
        else -> stringResource(R.string.design_verdict_sim_operator_cd, sim, carrier)
    }
    val netSpoken = stringResource(R.string.design_kit_net_type_cd, stringResource(netTypeLabelRes(netType)))
    val encryptionText = stringResource(encryption.textRes())
    val quality = dbm?.let { signalQualityOf(it) }
    val qualityLine = when {
        stale && !staleLabel.isNullOrBlank() -> staleLabel
        quality != null -> stringResource(R.string.design_verdict_sim_dbm_quality, stringResource(quality.wordRes))
        else -> stringResource(R.string.design_verdict_sim_dbm)
    }
    val valueText = dbm?.toString() ?: stringResource(R.string.design_kit_no_value)
    val spoken = spokenLabel(simSpoken, netSpoken, "$valueText $qualityLine", encryptionText, chartSummary, *meta.toTypedArray())
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Column(
        modifier = modifier
            .fillMaxWidth()
            .spokenGroup(spoken, onClick)
            .then(click)
            .padding(horizontal = ROW_PAD_H, vertical = ROW_PAD_V),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = name, style = type.cardTitle, color = colors.text1, modifier = Modifier.weight(1f))
            NjNetTypeChip(type = netType)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(VALUE_GAP),
        ) {
            Column(modifier = Modifier.width(NjMastTheme.sizes.simValueColumn).alpha(if (stale) STALE_ALPHA else 1f)) {
                Text(text = valueText, style = type.simValue, color = colors.text1)
                Text(text = qualityLine, style = type.sub, color = colors.text3, modifier = Modifier.padding(top = 4.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                SignalBars(bars = bars, modifier = Modifier.alpha(if (stale) STALE_ALPHA else 1f))
                Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(text = stringResource(R.string.design_verdict_sim_chart_start), style = type.chartAxis, color = colors.text4)
                    Text(text = stringResource(R.string.design_verdict_sim_chart_end), style = type.chartAxis, color = colors.text4)
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                NjSymbol(name = encryption.iconName(), contentDescription = null, color = colors.text2, size = META_ICON)
                Text(text = encryptionText, style = type.rowSub, color = colors.text2)
            }
            meta.filter { it.isNotBlank() }.forEach { item ->
                Text(text = item, style = type.rowSub, color = colors.text2)
            }
        }
    }
}

/**
 * Older form of [SimRow] for screens that still pass a plain list of recent values: it draws a card of
 * `surface1` with the new row inside. [sparkline] values that all lie between -140 and -40 are read as
 * dBm. Other values are scaled between their lowest and highest value. [showSparkline] false leaves the
 * chart out of the data (no bars). New screens use the other overload inside a grouped list.
 */
@Composable
fun SimRow(
    sim: Int,
    operator: String?,
    netType: ChartNetworkType?,
    sparkline: List<Float>,
    encryption: Encryption,
    modifier: Modifier = Modifier,
    sparklineSummary: String? = null,
    onClick: (() -> Unit)? = null,
    showSparkline: Boolean = true,
) {
    val levels = if (showSparkline) legacyLevels(sparkline) else emptyList()
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(NjMastTheme.colors.surface1),
    ) {
        SimRow(
            sim = sim,
            operator = operator,
            netType = netType,
            dbm = levels.lastOrNull(),
            bars = levels.map { SimBar(dbm = it, network = netType) },
            encryption = encryption,
            chartSummary = sparklineSummary,
            onClick = onClick,
        )
    }
}

/** Levels in dBm for old callers: finite values only, read as dBm or scaled onto the bar scale. */
internal fun legacyLevels(values: List<Float>): List<Int> {
    val finite = values.filter { it.isFinite() }
    if (finite.isEmpty()) return emptyList()
    val asDbm = finite.all { it >= SCALE_MIN_DBM && it <= -40f }
    if (asDbm) return finite.map { it.toInt() }
    val low = finite.min()
    val span = finite.max() - low
    return finite.map { value ->
        val fraction = if (span <= 0f) 0.5f else (value - low) / span
        (SCALE_MIN_DBM + fraction * (SCALE_MAX_DBM - SCALE_MIN_DBM)).toInt()
    }
}

/** The visible text of this encryption state. */
@StringRes
internal fun Encryption.textRes(): Int = when (this) {
    Encryption.Encrypted -> R.string.design_verdict_encrypted
    Encryption.NotEncrypted -> R.string.design_verdict_not_encrypted
    Encryption.Unknown -> R.string.design_verdict_encryption_unknown
    Encryption.ModemLogsEncrypted -> R.string.design_verdict_modem_logs_encrypted
}

/** The icon of this encryption state. Each state has its own shape, so colour never carries meaning. */
internal fun Encryption.iconName(): String = when (this) {
    Encryption.Encrypted -> "lock"
    Encryption.NotEncrypted -> "block"
    Encryption.Unknown -> "help"
    Encryption.ModemLogsEncrypted -> "visibility_off"
}

/**
 * The 60-minute filled bar chart: one rounded bar per sample, oldest first, on the fixed -140 to
 * -44 dBm scale. A sample with no reading leaves a gap. With no bars at all a thin base line in
 * `surface3` shows that nothing was read. Decorative for TalkBack: the row label carries the words.
 */
@Composable
private fun SignalBars(bars: List<SimBar>, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(CHART_HEIGHT)
            .decorativeChart(),
    ) {
        val baseHeight = 2.dp.toPx()
        drawRoundRect(
            color = colors.surface3,
            topLeft = Offset(0f, size.height - baseHeight),
            size = Size(size.width, baseHeight),
            cornerRadius = CornerRadius(baseHeight / 2),
        )
        if (bars.isEmpty()) return@Canvas
        val gap = BAR_GAP.toPx()
        val barWidth = ((size.width - gap * (bars.size - 1)) / bars.size).coerceAtLeast(1f)
        val radius = CornerRadius(minOf(barWidth / 2, 2.dp.toPx()))
        bars.forEachIndexed { index, bar ->
            val dbm = bar.dbm ?: return@forEachIndexed
            val height = (size.height * barFraction(dbm)).coerceAtLeast(baseHeight)
            drawRoundRect(
                color = bar.network?.let { colors.networkRampColor(it) } ?: colors.chartNeutral,
                topLeft = Offset(index * (barWidth + gap), size.height - height),
                size = Size(barWidth, height),
                cornerRadius = radius,
            )
        }
    }
}
