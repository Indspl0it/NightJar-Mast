package dev.nightjar.mast.ui.onboarding.guide

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.component.glossary.LegendList
import dev.nightjar.mast.ui.design.component.glossary.LegendTerm
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjTile
import dev.nightjar.mast.ui.design.component.kit.NjTileGrid
import dev.nightjar.mast.ui.design.component.kit.NjTileState
import dev.nightjar.mast.ui.design.glyph.VerdictGlyph
import dev.nightjar.mast.ui.design.glyph.VerdictKind
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.R

/** The kind of line sample of the encryption rows. */
internal enum class LineSample { SOLID, DASHED, DOTTED }

/**
 * The legend: network chips, encryption lines, cell trust marks, verdicts, states, chart marks and
 * check tiles. It ends with the "Not visible" limit line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LegendPage(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val colors = NjMastTheme.colors
    GuideFrame(
        title = stringResource(R.string.guide_legend_title),
        onBack = onBack,
        modifier = modifier,
    ) {
        Group(R.string.guide_legend_network) {
            NjCard {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                    verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
                ) {
                    ChartNetworkType.entries.forEach { NjNetTypeChip(type = it) }
                    NjNetTypeChip(type = null)
                }
                Text(
                    stringResource(R.string.guide_legend_network_line),
                    style = NjMastTheme.type.rowSub,
                    color = colors.text2,
                )
            }
        }
        Group(R.string.guide_legend_encryption) {
            NjCard(flush = true) {
                SampleRow(LineSample.SOLID, R.string.guide_legend_enc_solid, R.string.guide_legend_enc_solid_line)
                SampleRow(LineSample.DASHED, R.string.guide_legend_enc_dashed, R.string.guide_legend_enc_dashed_line)
                SampleRow(LineSample.DOTTED, R.string.guide_legend_enc_dotted, R.string.guide_legend_enc_dotted_line)
            }
        }
        Group(R.string.guide_legend_trust) {
            NjCard(flush = true) {
                MarkRow("check_circle", R.string.guide_legend_known, R.string.guide_legend_known_line)
                MarkRow("add_circle", R.string.guide_legend_new, R.string.guide_legend_new_line)
                MarkRow("block", R.string.guide_legend_untrusted, R.string.guide_legend_untrusted_line)
            }
        }
        Group(R.string.guide_legend_verdict) {
            NjCard(flush = true) {
                VerdictRow(VerdictKind.Ok, R.string.guide_legend_secure, R.string.guide_legend_secure_line)
                VerdictRow(VerdictKind.Info, R.string.guide_legend_info, R.string.guide_legend_info_line)
                VerdictRow(VerdictKind.Warn, R.string.guide_legend_suspicious, R.string.guide_legend_suspicious_line)
                VerdictRow(VerdictKind.Bad, R.string.guide_legend_threat, R.string.guide_legend_threat_line)
            }
            Text(
                stringResource(R.string.guide_legend_verdict_note),
                style = NjMastTheme.type.rowSub,
                color = colors.text2,
            )
        }
        Group(R.string.guide_legend_states) {
            LegendList(
                terms = listOf(
                    LegendTerm.Live,
                    LegendTerm.Limited,
                    LegendTerm.NotWatching,
                    LegendTerm.Starting,
                    LegendTerm.Applied,
                    LegendTerm.Held,
                    LegendTerm.Failed,
                    LegendTerm.Paused,
                    LegendTerm.Off,
                ),
            )
        }
        Group(R.string.guide_legend_charts) {
            NjCard {
                ChartLegend(
                    items = listOf(
                        LegendItem(stringResource(R.string.guide_legend_chart_threat), LegendSwatch.Dot(colors.text1)),
                        LegendItem(stringResource(R.string.guide_legend_chart_suspicious), LegendSwatch.Ring(colors.text1)),
                        LegendItem(stringResource(R.string.guide_legend_chart_change), LegendSwatch.Tick(colors.primary)),
                        LegendItem(stringResource(R.string.guide_legend_chart_hatch), LegendSwatch.Hatched),
                    ),
                )
            }
        }
        Group(R.string.guide_legend_checks) {
            NjTileGrid(
                tiles = listOf(
                    NjTile(
                        name = stringResource(R.string.guide_legend_check_clear),
                        icon = "check_circle",
                        state = NjTileState.Clear,
                    ),
                    NjTile(
                        name = stringResource(R.string.guide_legend_check_flagged),
                        icon = "flag",
                        state = NjTileState.Flagged,
                    ),
                    NjTile(
                        name = stringResource(R.string.guide_legend_check_not_visible),
                        icon = "radio_button_unchecked",
                        state = NjTileState.Dimmed,
                    ),
                ),
                columns = 3,
            )
            Text(
                stringResource(R.string.guide_legend_checks_note),
                style = NjMastTheme.type.rowSub,
                color = colors.text2,
            )
        }
    }
}

@Composable
private fun Group(title: Int, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(title))
        content()
    }
}

@Composable
private fun SampleRow(sample: LineSample, title: Int, line: Int) {
    NjRow(
        title = stringResource(title),
        sub = stringResource(line),
        lead = { LineSwatch(sample) },
    )
}

@Composable
private fun MarkRow(icon: String, title: Int, line: Int) {
    NjRow(
        title = stringResource(title),
        sub = stringResource(line),
        lead = { NjSymbol(name = icon, contentDescription = null, color = NjMastTheme.colors.text2) },
    )
}

@Composable
private fun VerdictRow(kind: VerdictKind, title: Int, line: Int) {
    NjRow(
        title = stringResource(title),
        sub = stringResource(line),
        lead = { VerdictGlyph(kind = kind, size = 28.dp) },
    )
}

/** A 40 dp wide line of one encryption style. */
@Composable
internal fun LineSwatch(sample: LineSample, color: Color = NjMastTheme.colors.text1) {
    Canvas(Modifier.size(width = SWATCH_WIDTH, height = SWATCH_HEIGHT).clearAndSetSemantics { }) {
        val y = size.height / 2f
        val stroke = 2.5.dp.toPx()
        val effect = when (sample) {
            LineSample.SOLID -> null
            LineSample.DASHED -> PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 5.dp.toPx()))
            LineSample.DOTTED -> PathEffect.dashPathEffect(floatArrayOf(0.1f, 5.dp.toPx()))
        }
        drawLine(
            color = color,
            start = Offset(0f, y),
            end = Offset(size.width, y),
            strokeWidth = stroke,
            cap = if (sample == LineSample.DOTTED) StrokeCap.Round else StrokeCap.Butt,
            pathEffect = effect,
        )
    }
}

private val SWATCH_WIDTH = 40.dp
private val SWATCH_HEIGHT = 20.dp
