package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.ui.design.component.kit.NjBanner
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjChip
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjLimitLine
import dev.nightjar.mast.ui.design.component.kit.NjNetTypeChip
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjTag
import dev.nightjar.mast.ui.design.component.protect.CellPin
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.vm.MapCell
import dev.nightjar.mast.ui.map.vm.MapCellDetail
import dev.nightjar.mast.ui.map.vm.MapContent
import dev.nightjar.mast.ui.map.vm.MapData
import dev.nightjar.mast.ui.map.vm.MapIncident
import dev.nightjar.mast.ui.map.vm.MapListTab
import dev.nightjar.mast.ui.map.vm.MapPanel
import dev.nightjar.mast.ui.map.vm.MapPlace
import dev.nightjar.mast.ui.map.vm.MapRange
import dev.nightjar.mast.ui.map.vm.MapSelection
import dev.nightjar.mast.ui.map.vm.MapUiState
import java.time.format.TextStyle

/** What the sheet can ask the screen to do. */
internal class MapSheetActions(
    val onRange: (MapRange) -> Unit,
    val onTab: (MapListTab) -> Unit,
    val onCell: (String) -> Unit,
    val onIncident: (Long) -> Unit,
    val onPlace: (String) -> Unit,
    val onCloseSelection: () -> Unit,
    val onOpenCell: (String) -> Unit,
    val onOpenIncident: (Long) -> Unit,
    val onClearCheck: () -> Unit,
    val onAllowLocation: () -> Unit,
)

private val SHEET_SIDE = 16.dp

/**
 * The content of the map sheet: the summary and the range choice (always), then the selection card,
 * the list tabs and the lists when the sheet is above the peek height.
 *
 * @param dataLine The map data line, or null when there is nothing to say.
 * @param expanded False at the peek height: only the summary and the range show.
 */
@Composable
internal fun ColumnScope.MapSheetBody(
    state: MapUiState,
    dataLine: String?,
    expanded: Boolean,
    actions: MapSheetActions,
    user: MapPosition? = null,
) {
    val data = (state.content as? MapContent.Ready)?.data
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = SHEET_SIDE),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SummaryLine(state, data)
        NjSegmented(
            segments = listOf(
                NjSegment(stringResource(R.string.mapscreen_range_day)),
                NjSegment(stringResource(R.string.mapscreen_range_week)),
                NjSegment(stringResource(R.string.mapscreen_range_month)),
            ),
            selectedIndex = state.range.ordinal,
            onSelect = { actions.onRange(MapRange.entries[it]) },
        )
    }
    if (!expanded) return
    Spacer(Modifier.size(8.dp))
    SheetList(state, data, dataLine, actions, Modifier.weight(1f), user)
}

/** Bolds each run of digits in [text]. The numbers lead the eye; the words stay regular. */
internal fun boldNumbers(text: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < text.length) {
        val digit = text[i].isDigit()
        var j = i
        while (j < text.length && text[j].isDigit() == digit) j++
        val part = text.substring(i, j)
        if (digit) withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(part) } else append(part)
        i = j
    }
}

@Composable
private fun SummaryLine(state: MapUiState, data: MapData?) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        when (state.content) {
            MapContent.Loading -> Text(stringResource(R.string.mapscreen_summary_loading), style = type.body, color = colors.text2)
            MapContent.Unavailable ->
                Text(stringResource(R.string.mapscreen_summary_unavailable), style = type.body, color = colors.text2)
            is MapContent.Ready -> {
                val ready = data ?: return@Row
                if (ready.isEmpty) {
                    Text(stringResource(R.string.mapscreen_summary_empty), style = type.body, color = colors.text2)
                } else {
                    val range = if (state.range == MapRange.DAY) {
                        stringResource(R.string.mapscreen_summary_today)
                    } else {
                        pluralStringResource(R.plurals.mapscreen_summary_days, state.range.days, state.range.days)
                    }
                    Text(boldNumbers(range), style = type.body, color = colors.text1)
                    Dot()
                    Text(
                        boldNumbers(pluralStringResource(R.plurals.mapscreen_summary_cells, ready.cells.size, ready.cells.size)),
                        style = type.body,
                        color = colors.text1,
                    )
                    if (ready.untrustedCells > 0) {
                        Dot()
                        CellPin(CellPinShape.Untrusted)
                        Text(
                            boldNumbers(stringResource(R.string.mapscreen_summary_untrusted, ready.untrustedCells)),
                            style = type.body,
                            color = colors.text1,
                        )
                    }
                }
            }
        }
        state.sim?.let { sim ->
            Box(Modifier.weight(1f, fill = false)) { NjTag(stringResource(R.string.mapscreen_sim_tag, sim.index + 1)) }
        }
    }
}

@Composable
private fun Dot() {
    Text("·", style = NjMastTheme.type.body, color = NjMastTheme.colors.text3)
}

@Composable
private fun SheetList(
    state: MapUiState,
    data: MapData?,
    dataLine: String?,
    actions: MapSheetActions,
    modifier: Modifier,
    user: MapPosition?,
) {
    val ready = data
    val mark = LocalMapMark.current
    LazyColumn(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "card") {
            Column(Modifier.padding(horizontal = SHEET_SIDE)) {
                SelectionCard(state.selection, ready, state.cellDetail, state.range, actions)
            }
        }
        item(key = "filters") {
            val check = state.check
            if (check != null) {
                Row(Modifier.padding(horizontal = SHEET_SIDE).padding(top = 8.dp)) {
                    NjChip(
                        label = stringResource(R.string.mapscreen_check_filter, checkTitle(check)),
                        selected = true,
                        icon = "close",
                        onClick = actions.onClearCheck,
                    )
                }
            }
        }
        item(key = "tabs") {
            NjSegmented(
                segments = listOf(
                    NjSegment(stringResource(R.string.mapscreen_tab_cells)),
                    NjSegment(stringResource(R.string.mapscreen_tab_incidents)),
                    NjSegment(stringResource(R.string.mapscreen_tab_places)),
                ),
                selectedIndex = state.tab.ordinal,
                onSelect = { actions.onTab(MapListTab.entries[it]) },
                modifier = Modifier.padding(horizontal = SHEET_SIDE, vertical = 8.dp),
            )
        }
        when {
            state.content == MapContent.Unavailable -> item(key = "unavailable") {
                NjEmptyLine(stringResource(R.string.mapscreen_unavailable), icon = "history", modifier = Modifier.padding(horizontal = SHEET_SIDE))
            }
            ready == null -> Unit
            else -> when (state.tab) {
                MapListTab.CELLS -> cellRows(ready.cells, user, actions)
                MapListTab.INCIDENTS -> incidentRows(ready.incidents, mark, actions)
                MapListTab.PLACES -> placeRows(ready.places, actions)
            }
        }
        item(key = "notices") {
            Column(
                Modifier.padding(horizontal = SHEET_SIDE).padding(top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (state.pickingPlace && state.panel == MapPanel.NONE) {
                    NjBanner(text = stringResource(R.string.mapscreen_pick_place), icon = "location_on")
                }
                if (ready != null && !ready.locationAvailable) {
                    NjBanner(
                        text = stringResource(R.string.mapscreen_location_off),
                        icon = "location_on",
                        actionLabel = stringResource(R.string.mapscreen_location_allow),
                        onAction = actions.onAllowLocation,
                    )
                }
                if (dataLine != null) NjLimitLine(dataLine)
                if (ready != null) {
                    if (ready.partial) NjLimitLine(stringResource(R.string.mapscreen_limit_partial))
                    if (ready.pathThinned || ready.hexesThinned) NjLimitLine(stringResource(R.string.mapscreen_limit_thinned))
                    if (ready.withoutPosition > 0) {
                        NjLimitLine(
                            pluralStringResource(R.plurals.mapscreen_limit_no_position, ready.withoutPosition, ready.withoutPosition),
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.cellRows(
    cells: List<MapCell>,
    user: MapPosition?,
    actions: MapSheetActions,
) {
    if (cells.isEmpty()) {
        item(key = "cells-empty") {
            NjEmptyLine(stringResource(R.string.mapscreen_empty_cells), icon = "cell_tower", modifier = Modifier.padding(horizontal = SHEET_SIDE))
        }
        return
    }
    items(cells, key = { "cell-${it.cellKey}" }) { cell ->
        CellListRow(cell, user, onClick = { actions.onCell(cell.cellKey) })
    }
}

/**
 * One cell in the list: the carrier and SIM with the network and band chip, then the distance and
 * direction from the phone with the time the cell was in use, then why the cell has its trust.
 */
@Composable
private fun CellListRow(cell: MapCell, user: MapPosition?, onClick: () -> Unit) {
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val context = LocalContext.current
    val carrier = carrierText(context, cell) ?: stringResource(R.string.mapscreen_row_carrier_unknown)
    val title = cell.sim?.let { stringResource(R.string.mapscreen_row_title_sim, carrier, it.index + 1) } ?: carrier
    val where = distanceDirectionText(context, user, cell)?.let {
        if (cell.positionIsEstimate) stringResource(R.string.mapscreen_row_estimated_where, it) else it
    }
    val sub = listOfNotNull(where, seenText(context, cell.seenFromMs, cell.seenToMs)).joinToString(" · ")
    val reason = reasonText(context, cell)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = SHEET_SIDE, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.width(24.dp).padding(top = 4.dp), contentAlignment = Alignment.Center) { CellPin(cell.pinShape()) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = type.rowTitle, color = colors.text1, modifier = Modifier.weight(1f, fill = false))
                NjNetTypeChip(cell.netType.toChart(), band = cell.band)
            }
            if (sub.isNotEmpty()) Text(sub, style = type.rowSub, color = colors.text2)
            if (reason != null) {
                Text(
                    reason,
                    style = type.rowSub,
                    color = if (cell.reasonIsStrong()) colors.text1 else colors.text3,
                    fontWeight = if (cell.reasonIsStrong()) FontWeight.Medium else null,
                )
            }
        }
    }
}

private fun LazyListScope.incidentRows(
    incidents: List<MapIncident>,
    mark: Color,
    actions: MapSheetActions,
) {
    if (incidents.isEmpty()) {
        item(key = "incidents-empty") {
            NjEmptyLine(stringResource(R.string.mapscreen_empty_incidents), icon = "error", modifier = Modifier.padding(horizontal = SHEET_SIDE))
        }
        return
    }
    items(incidents, key = { "incident-${it.id}" }) { incident ->
        NjRow(
            title = incidentTitle(incident.type),
            sub = stringResource(R.string.mapscreen_row_incident_sub, verdictWord(incident.verdict), dayTimeText(incident.openedMs)),
            lead = {
                IncidentMark(incident.verdict, description = incidentMarkDescription(incident), mark = mark)
            },
            onClick = { actions.onIncident(incident.id) },
        )
    }
}

private fun LazyListScope.placeRows(
    places: List<MapPlace>,
    actions: MapSheetActions,
) {
    if (places.isEmpty()) {
        item(key = "places-empty") {
            NjEmptyLine(stringResource(R.string.mapscreen_empty_places), icon = "location_on", modifier = Modifier.padding(horizontal = SHEET_SIDE))
        }
        return
    }
    items(places, key = { "place-${it.id}" }) { place ->
        val level = place.level
        NjRow(
            title = place.name,
            sub = if (level != null) {
                stringResource(R.string.mapscreen_row_place_sub, levelWord(level), distanceText(place.radiusM))
            } else {
                distanceText(place.radiusM)
            },
            lead = { CellPin(CellPinShape.Place) },
            onClick = { actions.onPlace(place.id) },
        )
    }
}

// ----- Selection cards.

@Composable
private fun SelectionCard(
    selection: MapSelection,
    data: MapData?,
    detail: MapCellDetail?,
    range: MapRange,
    actions: MapSheetActions,
) {
    if (data == null) return
    when (selection) {
        MapSelection.None -> Unit
        is MapSelection.Cell -> data.cells.firstOrNull { it.cellKey == selection.cellKey }?.let { cell ->
            CellCard(cell, detail?.takeIf { it.cellKey == cell.cellKey }, range, actions)
        }
        is MapSelection.Incident -> data.incidents.firstOrNull { it.id == selection.id }?.let { IncidentCard(it, actions) }
        is MapSelection.Place -> data.places.firstOrNull { it.id == selection.id }?.let { PlaceCard(it, actions) }
        is MapSelection.Hex -> data.hexes.firstOrNull { it.gridIndex == selection.gridIndex }?.let { HexCard(it, actions) }
    }
}

@Composable
private fun CardFrame(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .background(NjMastTheme.colors.surface2, NjMastTheme.shapes.tile)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content,
    )
}

@Composable
private fun CardTitle(title: String, lead: @Composable () -> Unit, trailing: @Composable () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        lead()
        Text(title, style = NjMastTheme.type.cardTitle, color = NjMastTheme.colors.text1, modifier = Modifier.weight(1f))
        trailing()
    }
}

@Composable
private fun Fact(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = NjMastTheme.type.sub, color = NjMastTheme.colors.text3)
        Text(value, style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
    }
}

@Composable
private fun CellCard(cell: MapCell, detail: MapCellDetail?, range: MapRange, actions: MapSheetActions) {
    val notKnown = stringResource(R.string.mapscreen_card_position_unknown)
    CardFrame {
        CardTitle(
            title = cellTitle(cell),
            lead = { CellPin(cell.pinShape()) },
            trailing = { NjNetTypeChip(cell.netType.toChart()) },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Fact(stringResource(R.string.mapscreen_card_carrier), cell.plmn ?: notKnown, Modifier.weight(1f))
            Fact(stringResource(R.string.mapscreen_card_trust), trustWord(cell.trust), Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Fact(
                stringResource(R.string.mapscreen_card_first_seen),
                detail?.firstSeenMs?.let { dayTimeText(it) } ?: notKnown,
                Modifier.weight(1f),
            )
            Fact(
                stringResource(R.string.mapscreen_card_last_seen),
                detail?.lastSeenMs?.let { dayTimeText(it) } ?: notKnown,
                Modifier.weight(1f),
            )
        }
        if (detail != null) UseStrip(detail, range)
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Fact(
                stringResource(R.string.mapscreen_card_position),
                when {
                    cell.positionIsEstimate -> cell.uncertaintyM?.let {
                        stringResource(R.string.mapscreen_card_position_estimated_value, distanceText(it))
                    } ?: stringResource(R.string.mapscreen_card_position_estimated)
                    else -> (cell.uncertaintyM ?: cell.rangeM)?.let {
                        stringResource(R.string.mapscreen_card_position_value, distanceText(it))
                    } ?: stringResource(R.string.mapscreen_card_position_unknown)
                },
                Modifier.weight(1f),
            )
            if (cell.linkedToIncident) {
                Fact(
                    stringResource(R.string.mapscreen_card_incident),
                    stringResource(R.string.mapscreen_card_incident_linked),
                    Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NjButton(
                stringResource(R.string.mapscreen_card_open),
                onClick = { actions.onOpenCell(cell.cellKey) },
                style = NjButtonStyle.Tonal,
                compact = true,
            )
            NjButton(
                stringResource(R.string.mapscreen_card_close),
                onClick = actions.onCloseSelection,
                style = NjButtonStyle.Secondary,
                compact = true,
            )
        }
    }
}

/**
 * How many times a SIM used the cell on each day of the range: one filled bar per day, its height by
 * the count. A day with no use shows a flat track. Ranges of a week or less label each day.
 */
@Composable
private fun UseStrip(detail: MapCellDetail, range: MapRange) {
    val colors = NjMastTheme.colors
    val max = detail.usesPerDay.maxOrNull()?.coerceAtLeast(1) ?: 1
    val labelDays = detail.days.size <= WEEK_DAYS
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.mapscreen_card_uses_label, rangeWord(range)),
                style = NjMastTheme.type.sub,
                color = colors.text3,
                modifier = Modifier.weight(1f),
            )
            Text(
                pluralStringResource(R.plurals.mapscreen_card_uses_count, detail.uses, detail.uses),
                style = NjMastTheme.type.sub,
                color = colors.text1,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(USE_BAR_HEIGHT),
            horizontalArrangement = Arrangement.spacedBy(if (labelDays) 6.dp else 2.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            detail.usesPerDay.forEach { count ->
                val fraction = if (count <= 0) 0f else (count.toFloat() / max).coerceIn(MIN_BAR, 1f)
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight(if (count <= 0) EMPTY_BAR else fraction)
                        .background(if (count <= 0) colors.surface3 else colors.text2, NjMastTheme.shapes.pill),
                )
            }
        }
        if (labelDays) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                detail.days.forEach { day ->
                    Text(
                        day.dayOfWeek.getDisplayName(TextStyle.NARROW, LocalConfiguration.current.locales[0]),
                        style = NjMastTheme.type.tag,
                        color = colors.text3,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun rangeWord(range: MapRange): String = stringResource(
    when (range) {
        MapRange.DAY -> R.string.mapscreen_range_day
        MapRange.WEEK -> R.string.mapscreen_range_week
        MapRange.MONTH -> R.string.mapscreen_range_month
    },
)

private const val WEEK_DAYS = 7
private const val MIN_BAR = 0.2f
private const val EMPTY_BAR = 0.08f
private val USE_BAR_HEIGHT = 28.dp

@Composable
private fun IncidentCard(incident: MapIncident, actions: MapSheetActions) {
    val mark = LocalMapMark.current
    CardFrame {
        CardTitle(
            title = incidentTitle(incident.type),
            lead = { IncidentMark(incident.verdict, description = incidentMarkDescription(incident), mark = mark) },
        )
        Text(
            stringResource(R.string.mapscreen_row_incident_sub, verdictWord(incident.verdict), dayTimeText(incident.openedMs)),
            style = NjMastTheme.type.body,
            color = NjMastTheme.colors.text2,
        )
        Text(
            stringResource(
                if (incident.source == IncidentPositionSource.PHONE_FIX) {
                    R.string.mapscreen_card_source_phone
                } else {
                    R.string.mapscreen_card_source_cell
                },
            ),
            style = NjMastTheme.type.sub,
            color = NjMastTheme.colors.text3,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NjButton(
                stringResource(R.string.mapscreen_card_open),
                onClick = { actions.onOpenIncident(incident.id) },
                style = NjButtonStyle.Tonal,
                compact = true,
            )
            NjButton(
                stringResource(R.string.mapscreen_card_close),
                onClick = actions.onCloseSelection,
                style = NjButtonStyle.Secondary,
                compact = true,
            )
        }
    }
}

@Composable
private fun PlaceCard(place: MapPlace, actions: MapSheetActions) {
    CardFrame {
        CardTitle(title = place.name, lead = { CellPin(CellPinShape.Place) })
        val level = place.level
        Text(
            if (level != null) {
                stringResource(R.string.mapscreen_row_place_sub, levelWord(level), distanceText(place.radiusM))
            } else {
                distanceText(place.radiusM)
            },
            style = NjMastTheme.type.body,
            color = NjMastTheme.colors.text2,
        )
        if (level != null) Text(levelLine(level), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text3)
        Text(stringResource(R.string.mapscreen_card_place_note), style = NjMastTheme.type.sub, color = NjMastTheme.colors.text3)
        NjButton(
            stringResource(R.string.mapscreen_card_close),
            onClick = actions.onCloseSelection,
            style = NjButtonStyle.Secondary,
            compact = true,
        )
    }
}

/**
 * The time in one hex cell, one row for each SIM and network type. The time of two SIMs is never
 * added: a phone with two SIMs shows one row for each SIM.
 */
@Composable
private fun HexCard(hex: HexCell, actions: MapSheetActions) {
    CardFrame {
        CardTitle(title = stringResource(R.string.mapscreen_card_hex_title), lead = { NjRowLead("map") })
        if (hex.timeByNetType.isEmpty()) {
            Text(stringResource(R.string.mapscreen_card_hex_empty), style = NjMastTheme.type.body, color = NjMastTheme.colors.text2)
        }
        hex.timeByNetType.sortedWith(compareBy({ it.sim?.index ?: Int.MAX_VALUE }, { -it.durationMs })).forEach { time ->
            val net = netLabel(time.netType)
            val label = time.sim?.let { stringResource(R.string.mapscreen_card_hex_row, stringResource(R.string.mapscreen_sim_tag, it.index + 1), net) }
                ?: stringResource(R.string.mapscreen_card_hex_row_no_sim, net)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
                Text(durationText(time.durationMs), style = NjMastTheme.type.mono, color = NjMastTheme.colors.text2)
            }
        }
        NjButton(
            stringResource(R.string.mapscreen_card_close),
            onClick = actions.onCloseSelection,
            style = NjButtonStyle.Secondary,
            compact = true,
        )
    }
}
