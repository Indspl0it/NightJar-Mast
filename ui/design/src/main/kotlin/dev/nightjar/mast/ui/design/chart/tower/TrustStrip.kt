package dev.nightjar.mast.ui.design.chart.tower

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.chartSummary
import dev.nightjar.mast.ui.design.component.kit.rememberNjTextFit
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.icon.NjSymbolStyle
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** The five checks of the tower trust check, in the order the strip shows them. */
enum class TrustStage(@param:StringRes internal val labelRes: Int) {
    /** This phone saw the tower here before. Judged from this phone's own cell history only. */
    SeenBefore(R.string.design_chart_tower_trust_seen_before),

    /** The claimed place of the tower agrees with the signal timing. */
    Distance(R.string.design_chart_tower_trust_distance),

    /** The band is normal for the network. */
    Band(R.string.design_chart_tower_trust_band),

    /** The tower advertises neighbour towers. */
    Neighbours(R.string.design_chart_tower_trust_neighbours),

    /** The tower offers encryption. */
    Encryption(R.string.design_chart_tower_trust_encryption),
}

/** The result of one trust check. */
enum class TrustResult {
    /** The check passed. It shows the ok tick. */
    Passed,

    /** The check failed. It shows the neutral fail glyph, never a severity colour. */
    Failed,

    /** The phone could not measure this check. It shows the neutral empty glyph. */
    NotMeasured,
}

/**
 * Data of the [TrustStrip]. A stage with no entry in [results] is [TrustResult.NotMeasured]: unknown
 * never reads as passed.
 */
@Immutable
data class TrustStripData(val results: Map<TrustStage, TrustResult>) {
    /** The result of [stage]. */
    fun resultOf(stage: TrustStage): TrustResult = results[stage] ?: TrustResult.NotMeasured
}

/**
 * The TalkBack summary of [data] in the locale of [resources], for example "Trust check: 4 of 5 failed.
 * Seen before failed, Distance failed, Band passed, Neighbours failed and Encryption failed."
 * The count is over the measured checks only.
 */
fun trustStripSummary(data: TrustStripData, resources: Resources): String {
    val measured = TrustStage.entries.count { data.resultOf(it) != TrustResult.NotMeasured }
    val failed = TrustStage.entries.count { data.resultOf(it) == TrustResult.Failed }
    val head = if (measured == 0) {
        resources.getString(R.string.design_chart_tower_trust_summary_none)
    } else {
        resources.getString(R.string.design_chart_tower_trust_summary_count, failed, measured)
    }
    val clauses = TrustStage.entries.map { stage ->
        val label = resources.getString(stage.labelRes)
        val res = when (data.resultOf(stage)) {
            TrustResult.Passed -> R.string.design_chart_tower_trust_passed
            TrustResult.Failed -> R.string.design_chart_tower_trust_failed
            TrustResult.NotMeasured -> R.string.design_chart_tower_trust_not_measured
        }
        resources.getString(res, label)
    }
    val list = resources.getString(R.string.design_chart_tower_trust_list, joinList(clauses, resources))
    return sentences(listOf(head, list), resources)
}

/** The Material Symbols icon of a result: a filled tick, a filled cross, or an empty circle. */
internal fun TrustResult.symbol(): String = when (this) {
    TrustResult.Passed -> "check_circle"
    TrustResult.Failed -> "cancel"
    TrustResult.NotMeasured -> "circle"
}

/** Passed and failed icons are filled; the not-measured circle is outlined. */
internal fun TrustResult.symbolStyle(): NjSymbolStyle = when (this) {
    TrustResult.Passed, TrustResult.Failed -> NjSymbolStyle.Active
    TrustResult.NotMeasured -> NjSymbolStyle.Regular
}

/** The icon colour of a result: `text1`, or `text3` for a check that was not measured. */
internal fun NjColors.trustIconColor(result: TrustResult): Color = when (result) {
    TrustResult.Passed, TrustResult.Failed -> text1
    TrustResult.NotMeasured -> text3
}

/** The label colour of a result: a failed check reads first (bold `text1`), a passed one recedes. */
internal fun NjColors.trustLabelColor(result: TrustResult): Color = when (result) {
    TrustResult.Failed -> text1
    TrustResult.Passed -> text2
    TrustResult.NotMeasured -> text3
}

/**
 * The colour of the bar under a stage: passed `text2`, failed `text1` (and taller), not measured
 * `text4` dashes. No accent and no severity colour: the strip is neutral.
 */
internal fun NjColors.trustBarColor(result: TrustResult): Color = when (result) {
    TrustResult.Passed -> text2
    TrustResult.Failed -> text1
    TrustResult.NotMeasured -> text4
}

/* Trust strip geometry of the kit (`.tstrip`, `.ts`). */
private val STAGE_ICON = 22.dp
private val STAGE_COLUMN_GAP = 6.dp
private val STAGE_ITEM_GAP = 6.dp
private val STAGE_BAR = 4.dp
private val STAGE_BAR_FAILED = 6.dp
private val STAGE_DASH_ON = 2.dp
private val STAGE_DASH_OFF = 3.dp
private val STACKED_BAR_WIDTH = 28.dp

/** The label style of the strip: 11 sp, 1.2 line height, two lines reserved (kit `.ts`). */
@Composable
private fun trustLabelStyle(result: TrustResult): TextStyle {
    val base = NjMastTheme.type.chartAxis.copy(lineHeight = 1.2.em)
    return if (result == TrustResult.Failed) base.copy(fontWeight = FontWeight.Bold) else base
}

/** The short bar under a stage. A failed stage draws taller; a stage that was not measured draws dashed. */
@Composable
private fun StageBar(result: TrustResult, modifier: Modifier) {
    val colour = NjMastTheme.colors.trustBarColor(result)
    val height = if (result == TrustResult.Failed) STAGE_BAR_FAILED else STAGE_BAR
    Canvas(modifier.height(STAGE_BAR_FAILED)) {
        val h = height.toPx()
        val top = (size.height - h) / 2f
        val corner = CornerRadius(h / 2f)
        if (result == TrustResult.NotMeasured) {
            val on = STAGE_DASH_ON.toPx()
            val step = on + STAGE_DASH_OFF.toPx()
            var x = 0f
            while (x < size.width) {
                drawRect(colour, Offset(x, top), Size(minOf(on, size.width - x), h))
                x += step
            }
        } else {
            drawRoundRect(colour, Offset(0f, top), Size(size.width, h), corner)
        }
    }
}

/**
 * The cell trust check strip (kit `.tstrip`): five equal columns, 6 dp apart. Each column shows a 22 dp
 * Material Symbol (filled tick for passed, filled cross for failed, empty circle for not measured), the
 * stage label in 11 sp with two lines reserved, and a short bar: passed `text2`, failed `text1` and
 * taller, not measured `text4` dashes. A failed label is bold `text1`; a not-measured stage is dimmed
 * to `text3`. The reason a stage was not measured belongs in the note line the screen puts under the
 * strip ("Unavailable on 5G"), not in the strip.
 *
 * The strip uses no severity and no accent colour. It is one semantics node with the summary sentence.
 * The stage order follows the layout direction. When the longest word of a label does not fit in a
 * fifth of the width (large font sizes), the stages stack one per line with the label beside the icon,
 * so no word is ever broken in the middle.
 */
@Composable
fun TrustStrip(data: TrustStripData, modifier: Modifier = Modifier) {
    val resources = LocalResources.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val summary = remember(data, resources, configuration) { trustStripSummary(data, resources) }
    val colors = NjMastTheme.colors
    val fit = rememberNjTextFit()
    val boldLabel = trustLabelStyle(TrustResult.Failed)
    BoxWithConstraints(modifier = modifier.fillMaxWidth().chartSummary(summary)) {
        val gapPx = with(density) { STAGE_COLUMN_GAP.roundToPx() }
        val count = TrustStage.entries.size
        val share = (constraints.maxWidth - gapPx * (count - 1)) / count
        val wordsFit = TrustStage.entries.all { stage ->
            fit.longestWord(resources.getString(stage.labelRes), boldLabel) <= share
        }
        if (!wordsFit) {
            Column(verticalArrangement = Arrangement.spacedBy(STAGE_ITEM_GAP)) {
                for (stage in TrustStage.entries) {
                    val result = data.resultOf(stage)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(STAGE_ITEM_GAP * 2),
                    ) {
                        StageIcon(result)
                        Text(
                            text = resources.getString(stage.labelRes),
                            style = trustLabelStyle(result),
                            color = colors.trustLabelColor(result),
                            modifier = Modifier.weight(1f),
                        )
                        StageBar(result, Modifier.width(STACKED_BAR_WIDTH))
                    }
                }
            }
            return@BoxWithConstraints
        }
        val twoLines = with(density) { (trustLabelStyle(TrustResult.Passed).fontSize.toPx() * 1.2f * 2f).toDp() }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(STAGE_COLUMN_GAP)) {
            for (stage in TrustStage.entries) {
                val result = data.resultOf(stage)
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(STAGE_ITEM_GAP),
                ) {
                    StageIcon(result)
                    Text(
                        text = resources.getString(stage.labelRes),
                        style = trustLabelStyle(result),
                        color = colors.trustLabelColor(result),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().heightIn(min = twoLines),
                    )
                    StageBar(result, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun StageIcon(result: TrustResult, size: Dp = STAGE_ICON) {
    NjSymbol(
        name = result.symbol(),
        contentDescription = null,
        size = size,
        color = NjMastTheme.colors.trustIconColor(result),
        style = result.symbolStyle(),
    )
}
