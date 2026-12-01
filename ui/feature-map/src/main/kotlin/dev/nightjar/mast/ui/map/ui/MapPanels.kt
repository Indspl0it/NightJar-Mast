package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChipItem
import dev.nightjar.mast.ui.design.component.kit.NjChipRow
import dev.nightjar.mast.ui.design.component.kit.NjField
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.protect.CellPin
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.vm.AddPlaceDraft
import dev.nightjar.mast.ui.map.vm.MapLayers
import dev.nightjar.mast.ui.map.vm.PlaceSaveState

// ----- Layers.

private enum class LayerRow { CELLS, PATH, INCIDENTS, PLACES, HISTORY }

/**
 * The layers sheet: one switch for each layer and the legend of the marks. The choice saves at once
 * and stays for the next visit. A month shows hex cells in place of the path; the legend says so.
 */
@Composable
internal fun LayersSheet(
    layers: MapLayers,
    onChange: ((MapLayers) -> MapLayers) -> Unit,
    onDismiss: () -> Unit,
) {
    val title = stringResource(R.string.mapscreen_layers_title)
    val mark = LocalMapMark.current
    NjSheetScaffold(paneTitle = title, onDismiss = onDismiss) {
        NjSheetTitle(title)
        NjGroupedList(items = LayerRow.entries.toList(), inSheet = true) { row ->
            when (row) {
                LayerRow.CELLS -> SwitchRow(
                    lead = { CellPin(CellPinShape.Known) },
                    title = stringResource(R.string.mapscreen_layers_cells),
                    sub = stringResource(R.string.mapscreen_layers_cells_sub),
                    checked = layers.cells,
                ) { on -> onChange { it.copy(cells = on) } }
                LayerRow.PATH -> SwitchRow(
                    lead = { PathSample(Modifier.size(width = 28.dp, height = 16.dp)) },
                    title = stringResource(R.string.mapscreen_layers_path),
                    sub = stringResource(R.string.mapscreen_layers_path_sub),
                    checked = layers.path,
                ) { on -> onChange { it.copy(path = on) } }
                LayerRow.INCIDENTS -> SwitchRow(
                    lead = {
                        IncidentMark(Verdict.LIKELY_ATTACK, description = stringResource(R.string.mapscreen_legend_likely), mark = mark)
                    },
                    title = stringResource(R.string.mapscreen_layers_incidents),
                    sub = stringResource(R.string.mapscreen_layers_incidents_sub),
                    checked = layers.incidents,
                ) { on -> onChange { it.copy(incidents = on) } }
                LayerRow.PLACES -> SwitchRow(
                    lead = { CellPin(CellPinShape.Place) },
                    title = stringResource(R.string.mapscreen_layers_places),
                    sub = stringResource(R.string.mapscreen_layers_places_sub),
                    checked = layers.places,
                ) { on -> onChange { it.copy(places = on) } }
                LayerRow.HISTORY -> SwitchRow(
                    lead = { HistorySample() },
                    title = stringResource(R.string.mapscreen_layers_history),
                    sub = stringResource(R.string.mapscreen_layers_history_sub),
                    checked = layers.history,
                ) { on -> onChange { it.copy(history = on) } }
            }
        }
        NjSectionLabel(
            title = stringResource(R.string.mapscreen_legend_title),
            aside = stringResource(R.string.mapscreen_legend_aside),
        )
        Legend(mark)
    }
}

@Composable
private fun SwitchRow(
    lead: @Composable () -> Unit,
    title: String,
    sub: String,
    checked: Boolean,
    onChecked: (Boolean) -> Unit,
) {
    val colors = NjMastTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.width(32.dp), contentAlignment = Alignment.Center) { lead() }
        Column(Modifier.weight(1f)) {
            Text(title, style = NjMastTheme.type.rowTitle, color = colors.text1)
            Text(sub, style = NjMastTheme.type.rowSub, color = colors.text2)
        }
        NjSwitch(checked = checked, onCheckedChange = onChecked, contentDescription = title)
    }
}

@Composable
private fun PathSample(modifier: Modifier) {
    val colors = NjMastTheme.colors
    Canvas(modifier) {
        val d = density
        val first = colors.networkRampColor(ChartNetworkType.FiveG)
        val second = colors.networkRampColor(ChartNetworkType.FourG)
        val third = colors.networkRampColor(ChartNetworkType.TwoG)
        val width = 3f * d
        drawLine(first, Offset(1f * d, 12f * d), Offset(11f * d, 12f * d), strokeWidth = width, cap = StrokeCap.Round)
        drawLine(second, Offset(11f * d, 12f * d), Offset(18f * d, 5f * d), strokeWidth = width, cap = StrokeCap.Round)
        drawLine(
            third,
            Offset(18f * d, 5f * d),
            Offset(27f * d, 5f * d),
            strokeWidth = width,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f * d, 2.5f * d)),
        )
    }
}

@Composable
private fun HistorySample() {
    val color = NjMastTheme.colors.text2
    Canvas(Modifier.size(16.dp)) {
        drawCircle(color, radius = 3.4.dp.toPx(), style = Stroke(width = 1.4.dp.toPx()))
    }
}

@Composable
private fun Legend(mark: Color) {
    val colors = NjMastTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val entries: List<Pair<Glyph, Int>> = listOf(
            Glyph.KNOWN to R.string.mapscreen_legend_known,
            Glyph.NEW to R.string.mapscreen_legend_new,
            Glyph.UNTRUSTED to R.string.mapscreen_legend_untrusted,
            Glyph.CLUSTER to R.string.mapscreen_legend_cluster,
            Glyph.LIKELY to R.string.mapscreen_legend_likely,
            Glyph.WORTH to R.string.mapscreen_legend_worth,
            Glyph.PLACE to R.string.mapscreen_legend_place,
            Glyph.HEX to R.string.mapscreen_legend_hex,
        )
        entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                pair.forEach { (glyph, label) ->
                    Row(
                        Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(Modifier.width(36.dp), contentAlignment = Alignment.Center) { GlyphView(glyph, mark) }
                        Text(stringResource(label), style = NjMastTheme.type.sub, color = colors.text2)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 6.dp)) {
            listOf(
                ChartNetworkType.FiveG to R.string.mapscreen_net_5g,
                ChartNetworkType.FourG to R.string.mapscreen_net_4g,
                ChartNetworkType.ThreeG to R.string.mapscreen_net_3g,
                ChartNetworkType.TwoG to R.string.mapscreen_net_2g,
            ).forEach { (type, label) ->
                LineKey(colors.networkRampColor(type), CipherStyle.SOLID, stringResource(label))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.padding(top = 4.dp)) {
            LineKey(colors.text2, CipherStyle.SOLID, stringResource(R.string.mapscreen_legend_encrypted))
            LineKey(colors.text2, CipherStyle.DASHED, stringResource(R.string.mapscreen_legend_not_encrypted))
            LineKey(colors.text2, CipherStyle.DOTTED, stringResource(R.string.mapscreen_legend_not_visible))
        }
    }
}

private enum class Glyph { KNOWN, NEW, UNTRUSTED, CLUSTER, LIKELY, WORTH, PLACE, HEX }

@Composable
private fun GlyphView(glyph: Glyph, mark: Color) {
    when (glyph) {
        Glyph.KNOWN -> CellPin(CellPinShape.Known)
        Glyph.NEW -> CellPin(CellPinShape.New)
        Glyph.UNTRUSTED -> CellPin(CellPinShape.Untrusted)
        Glyph.CLUSTER -> ClusterSample()
        Glyph.LIKELY -> IncidentMark(Verdict.LIKELY_ATTACK, description = "", mark = mark)
        Glyph.WORTH -> IncidentMark(Verdict.WORTH_A_LOOK, description = "", mark = mark)
        Glyph.PLACE -> CellPin(CellPinShape.Place)
        Glyph.HEX -> HexSample()
    }
}

private enum class CipherStyle { SOLID, DASHED, DOTTED }

@Composable
private fun LineKey(color: Color, style: CipherStyle, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(Modifier.size(width = 28.dp, height = 8.dp)) {
            val d = density
            val effect = when (style) {
                CipherStyle.SOLID -> null
                CipherStyle.DASHED -> PathEffect.dashPathEffect(floatArrayOf(5f * d, 4f * d))
                CipherStyle.DOTTED -> PathEffect.dashPathEffect(floatArrayOf(1f * d, 4f * d))
            }
            drawLine(
                color,
                Offset(1f * d, size.height / 2),
                Offset(27f * d, size.height / 2),
                strokeWidth = 3f * d,
                cap = if (style == CipherStyle.SOLID) StrokeCap.Round else StrokeCap.Butt,
                pathEffect = effect,
            )
        }
        Text(label, style = NjMastTheme.type.sub, color = NjMastTheme.colors.text2)
    }
}

@Composable
private fun ClusterSample() {
    val colors = NjMastTheme.colors
    Box(
        Modifier.size(24.dp).background(colors.surface3, NjMastTheme.shapes.pill),
        contentAlignment = Alignment.Center,
    ) {
        Text("6", style = NjMastTheme.type.tag, color = colors.text1)
    }
}

@Composable
private fun HexSample() {
    val tint = NjMastTheme.colors.networkRampColor(ChartNetworkType.FourG)
    Canvas(Modifier.size(20.dp)) {
        val shape = hexPath(size.width / 2, size.height / 2, size.minDimension / 2 - 1.dp.toPx())
        drawPath(shape, tint.copy(alpha = 0.3f), style = Fill)
        drawPath(shape, tint, style = Stroke(width = 1.dp.toPx()))
    }
}

private fun DrawScope.hexPath(cx: Float, cy: Float, r: Float): Path = Path().apply {
    for (i in 0 until 6) {
        val angle = Math.toRadians(60.0 * i - 30.0)
        val x = cx + r * kotlin.math.cos(angle).toFloat()
        val y = cy + r * kotlin.math.sin(angle).toFloat()
        if (i == 0) moveTo(x, y) else lineTo(x, y)
    }
    close()
}

// ----- Add place.

/** What the add-place sheet can ask for. */
internal class AddPlaceActions(
    val onName: (String) -> Unit,
    val onLevel: (Level) -> Unit,
    val onRadius: (Int) -> Unit,
    val onSave: () -> Unit,
    val onDismiss: () -> Unit,
)

/**
 * The sheet that adds a place at the point the user pressed: a name, a level and a radius. The place
 * saves in the place rules, so it also shows in Protect.
 */
@Composable
internal fun AddPlaceSheet(draft: AddPlaceDraft, actions: AddPlaceActions) {
    val title = stringResource(R.string.mapscreen_place_title)
    NjSheetScaffold(paneTitle = title, onDismiss = actions.onDismiss) {
        NjSheetTitle(title, effect = stringResource(R.string.mapscreen_place_lead))
        NjField(
            value = draft.name,
            onValueChange = actions.onName,
            label = stringResource(R.string.mapscreen_place_name),
            placeholder = stringResource(R.string.mapscreen_place_name_hint),
            supporting = when (draft.save) {
                PlaceSaveState.FULL -> stringResource(R.string.mapscreen_place_full)
                PlaceSaveState.FAILED -> stringResource(R.string.mapscreen_place_failed)
                else -> null
            },
            error = draft.save == PlaceSaveState.FULL || draft.save == PlaceSaveState.FAILED,
        )
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NjSectionLabel(title = stringResource(R.string.mapscreen_place_level))
            NjSegmented(
                segments = Level.entries.map { NjSegment(levelWord(it)) },
                selectedIndex = draft.level.ordinal,
                onSelect = { actions.onLevel(Level.entries[it]) },
            )
            Text(levelLine(draft.level), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text3)
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            NjSectionLabel(title = stringResource(R.string.mapscreen_place_radius))
            NjChipRow(
                chips = AddPlaceDraft.RADIUS_CHOICES_M.map { NjChipItem(radiusLabel(it), selected = it == draft.radiusM) },
                onChipClick = { actions.onRadius(AddPlaceDraft.RADIUS_CHOICES_M[it]) },
            )
        }
        NjButton(
            text = stringResource(
                if (draft.save == PlaceSaveState.SAVING) R.string.mapscreen_place_saving else R.string.mapscreen_place_save,
            ),
            onClick = actions.onSave,
            enabled = draft.canSave,
            style = NjButtonStyle.Primary,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            stringResource(R.string.mapscreen_place_note),
            style = NjMastTheme.type.sub,
            color = NjMastTheme.colors.text3,
        )
    }
}

@Composable
private fun radiusLabel(metres: Int): String = stringResource(
    when (metres) {
        250 -> R.string.mapscreen_place_radius_250
        500 -> R.string.mapscreen_place_radius_500
        1_000 -> R.string.mapscreen_place_radius_1000
        else -> R.string.mapscreen_place_radius_5000
    },
)
