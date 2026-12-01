package dev.nightjar.mast.ui.protect.rules.places

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.ui.design.chart.core.ChartLegend
import dev.nightjar.mast.ui.design.chart.core.LegendItem
import dev.nightjar.mast.ui.design.chart.core.LegendSwatch
import dev.nightjar.mast.ui.design.component.kit.NjBadgeTone
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjButtonStyle
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjChipItem
import dev.nightjar.mast.ui.design.component.kit.NjChipRow
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjHeaderCard
import dev.nightjar.mast.ui.design.component.kit.NjField
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjSectionLabel
import dev.nightjar.mast.ui.design.component.kit.NjSegment
import dev.nightjar.mast.ui.design.component.kit.NjSegmented
import dev.nightjar.mast.ui.design.component.kit.NjSheetScaffold
import dev.nightjar.mast.ui.design.component.kit.NjSheetTitle
import dev.nightjar.mast.ui.design.component.kit.NjSnackbarHost
import dev.nightjar.mast.ui.design.component.kit.NjSwitch
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.protect.R

/**
 * The places rules screen (`Rules("places")`): the place state, a map preview of the saved places,
 * the places with a switch each, and the editor of one place.
 *
 * @param onBack goes back.
 * @param onPickOnMap opens the map, where a long press on a point adds a place.
 */
@Composable
fun PlacesRulesRoute(
    onBack: () -> Unit,
    onPickOnMap: () -> Unit = {},
    viewModel: PlacesRulesViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val noticeText = state.notice?.let { stringResource(it.textRes()) }
    LaunchedEffect(state.notice) {
        if (noticeText != null) {
            viewModel.onNoticeShown()
            snackbar.showSnackbar(noticeText)
        }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        PlacesRulesScreen(
            state = state,
            onBack = onBack,
            actions = PlacesActions(
                onAddPlace = viewModel::onAddPlace,
                onAddCity = viewModel::onAddCity,
                onPickOnMap = onPickOnMap,
                onCityQuery = viewModel::onCityQuery,
                onCityPick = viewModel::onCityPick,
                onCityArea = viewModel::onCityArea,
                onCityLevel = viewModel::onCityLevel,
                onCitySave = viewModel::onCitySave,
                onCityCancel = viewModel::onCityCancel,
                onEditPlace = viewModel::onEditPlace,
                onToggle = viewModel::onToggleEnabled,
                onLevel = viewModel::onEditorLevel,
                onRadius = viewModel::onEditorRadius,
                onEnabled = viewModel::onEditorEnabled,
                onSave = viewModel::onSaveEditor,
                onDelete = viewModel::onDeletePlace,
                onCancel = viewModel::onCancelEditor,
            ),
        )
        NjSnackbarHost(hostState = snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** The taps of the places rules screen. */
data class PlacesActions(
    val onAddPlace: () -> Unit = {},
    val onAddCity: () -> Unit = {},
    val onPickOnMap: () -> Unit = {},
    val onCityQuery: (String) -> Unit = {},
    val onCityPick: (City) -> Unit = {},
    val onCityArea: (CityArea) -> Unit = {},
    val onCityLevel: (Level) -> Unit = {},
    val onCitySave: () -> Unit = {},
    val onCityCancel: () -> Unit = {},
    val onEditPlace: (String) -> Unit = {},
    val onToggle: (String, Boolean) -> Unit = { _, _ -> },
    val onLevel: (Level) -> Unit = {},
    val onRadius: (Int) -> Unit = {},
    val onEnabled: (Boolean) -> Unit = {},
    val onSave: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onCancel: () -> Unit = {},
)

/** The stateless places rules screen. */
@Composable
fun PlacesRulesScreen(state: PlacesRulesUiState, onBack: () -> Unit, actions: PlacesActions) {
    val spacing = NjMastTheme.spacing
    Box(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        Column(modifier = Modifier.fillMaxSize()) {
            NjTopBar(title = stringResource(R.string.rules_places_title), onBack = onBack)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = spacing.screenSide, vertical = spacing.m),
                verticalArrangement = Arrangement.spacedBy(spacing.screenGap),
            ) {
                Header(state)
                val places = state.places
                when {
                    places == null -> NjEmptyLine(
                        text = stringResource(R.string.rules_places_no_store),
                        icon = "location_on",
                    )
                    // No places: the header says so. A second "No places" card would repeat it.
                    places.isEmpty() -> Unit
                    else -> {
                        MapSection(places)
                        PlaceList(places, state, actions)
                    }
                }
                if (places != null) {
                    state.editor?.let { PlaceEditorCard(it, state.saving, actions) }
                    if (state.editor == null) AddPlace(actions)
                }
            }
        }
        state.cityPicker?.let { CitySheet(it, actions) }
    }
}

@Composable
private fun Header(state: PlacesRulesUiState) {
    val default = state.defaultLevel?.let { stringResource(it.textRes()) }
    val here = state.hereLevel?.let { stringResource(it.textRes()) }
    val noPlaces = state.places?.isEmpty() == true
    val (title, sub) = when {
        noPlaces -> stringResource(R.string.rules_places_head_none) to null
        else -> when (state.placeState) {
            TriggerRowState.Active -> {
                val activeName = state.activeId?.let { id ->
                    state.places?.firstOrNull { it.id == id }?.let { row ->
                        row.name ?: stringResource(R.string.rules_places_item, row.number)
                    }
                }
                (activeName ?: stringResource(R.string.rules_places_head_in)) to
                    here?.let {
                        if (default != null) {
                            stringResource(R.string.rules_places_head_in_sub, it, default)
                        } else {
                            stringResource(R.string.rules_places_head_in_sub_short, it)
                        }
                    }
            }
            TriggerRowState.Waiting ->
                stringResource(R.string.rules_places_head_out) to
                    default?.let { stringResource(R.string.rules_places_head_out_sub, it) }
            TriggerRowState.NotSetUp -> stringResource(R.string.rules_places_head_off) to
                stringResource(R.string.rules_places_head_off_sub)
            TriggerRowState.On -> stringResource(R.string.rules_places_head_on) to null
            TriggerRowState.Unknown, TriggerRowState.NotAvailable ->
                stringResource(R.string.rules_places_head_unknown) to null
        }
    }
    NjHeaderCard(
        title = title,
        icon = "location_on",
        tone = NjBadgeTone.Neutral,
        subLines = listOfNotNull(sub),
    )
}

@Composable
private fun MapSection(places: List<PlaceRow>) {
    val resources = LocalContext.current.resources
    val items = remember(places, resources) { places.mapNotNull { it.toMapItem(resources) } }
    if (items.isEmpty()) return
    val colors = NjMastTheme.colors
    val scaleLabel = remember(resources) { { metres: Int -> radiusLabel(resources, metres) } }
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        PlacesMapPreview(items = items, scaleLabel = scaleLabel)
        ChartLegend(
            listOf(
                LegendItem(stringResource(R.string.rules_places_key_radius), LegendSwatch.Stroke(colors.text2, dashed = true)),
                LegendItem(stringResource(R.string.rules_places_key_level), LegendSwatch.Fill(colors.text3.copy(alpha = 0.30f))),
            ),
            modifier = Modifier.padding(horizontal = NjMastTheme.spacing.xs),
        )
    }
}

private fun PlaceRow.toMapItem(resources: Resources): PlacesMapItem? {
    val centreLat = lat ?: return null
    val centreLon = lon ?: return null
    return PlacesMapItem(
        lat = centreLat,
        lon = centreLon,
        radiusM = radiusM,
        name = name ?: resources.getString(R.string.rules_places_item, number),
        radiusLabel = radiusLabel(resources, radiusM),
        level = level,
        enabled = enabled,
    )
}

@Composable
private fun PlaceList(places: List<PlaceRow>, state: PlacesRulesUiState, actions: PlacesActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(
            title = stringResource(R.string.rules_places_saved_title),
            aside = places.size.toString(),
        )
        NjGroupedList(items = places) { place ->
            PlaceListRow(place, active = state.activeId == place.id, open = state.editor?.id == place.id, actions = actions)
        }
    }
}

/**
 * One place: the icon (a city or a point), the name, the area and the level, and "Active now" when
 * the phone is in the place. A tap on the row opens its editor, where the switch is.
 */
@Composable
private fun PlaceListRow(place: PlaceRow, active: Boolean, open: Boolean, actions: PlacesActions) {
    val name = place.name ?: stringResource(R.string.rules_places_item, place.number)
    val level = place.level?.let { stringResource(it.textRes()) } ?: stringResource(R.string.rules_places_custom)
    val area = if (place.outlined) stringResource(R.string.rules_places_area_boundary) else radiusText(place.radiusM)
    val line = stringResource(
        if (place.city) R.string.rules_places_row_city else R.string.rules_places_row_point,
        area,
        level,
    )
    val sub = if (place.enabled) line else stringResource(R.string.rules_places_row_off, line)
    val colors = NjMastTheme.colors
    NjRow(
        title = name,
        sub = sub,
        lead = { NjRowLead(if (place.city) "location_city" else "location_on") },
        end = if (active) stringResource(R.string.rules_places_active_now) else null,
        showChevron = !active,
        modifier = if (open) Modifier.background(colors.surface2) else Modifier,
        onClick = { actions.onEditPlace(place.id) },
    )
}

@Composable
private fun AddPlace(actions: PlacesActions) {
    Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s)) {
        NjSectionLabel(title = stringResource(R.string.rules_places_add))
        NjGroupedList(items = ADD_METHODS) { method ->
            val (title, sub, icon, onClick) = when (method) {
                AddMethod.CITY -> AddRow(R.string.rules_places_add_city, R.string.rules_places_add_city_sub, "search", actions.onAddCity)
                AddMethod.HERE -> AddRow(R.string.rules_places_add_here, R.string.rules_places_add_here_sub, "my_location", actions.onAddPlace)
                AddMethod.MAP -> AddRow(R.string.rules_places_add_map, R.string.rules_places_add_map_sub, "location_on", actions.onPickOnMap)
            }
            NjRow(
                title = stringResource(title),
                sub = stringResource(sub),
                lead = { NjRowLead(icon) },
                showChevron = true,
                onClick = onClick,
            )
        }
    }
}

private enum class AddMethod { CITY, HERE, MAP }

private val ADD_METHODS = AddMethod.entries.toList()

private data class AddRow(val title: Int, val sub: Int, val icon: String, val onClick: () -> Unit)

/**
 * The city search sheet: the search field, the results, the area, the level and the buttons. The
 * list is on this phone, so no search goes to a server.
 */
@Composable
private fun CitySheet(picker: CityPicker, actions: PlacesActions) {
    val title = stringResource(R.string.rules_places_city_title)
    val spacing = NjMastTheme.spacing
    NjSheetScaffold(paneTitle = title, onDismiss = actions.onCityCancel) {
        NjSheetTitle(title)
        NjField(
            value = picker.query,
            onValueChange = actions.onCityQuery,
            placeholder = stringResource(R.string.rules_places_city_hint),
            enabled = !picker.saving,
        )
        CityResults(picker, actions)
        picker.selected?.let { city ->
            Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
                NjSectionLabel(title = stringResource(R.string.rules_places_city_area))
                val boundary = if (picker.boundaryAvailable) listOf(CityArea.Boundary) else emptyList()
                val areas = boundary + picker.radiusChoicesM.map { CityArea.Radius(it) }
                NjChipRow(
                    chips = areas.map { area ->
                        val label = when (area) {
                            CityArea.Boundary -> stringResource(R.string.rules_places_area_boundary)
                            is CityArea.Radius -> radiusText(area.metres)
                        }
                        NjChipItem(label, selected = area == picker.area)
                    },
                    onChipClick = { index -> areas.getOrNull(index)?.let(actions.onCityArea) },
                )
                Text(
                    text = when (picker.area) {
                        CityArea.Boundary -> stringResource(R.string.rules_places_city_area_boundary_note, city.region.ifBlank { city.country })
                        else -> stringResource(R.string.rules_places_city_area_radius_note)
                    },
                    style = NjMastTheme.type.sub,
                    color = NjMastTheme.colors.text3,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
                NjSectionLabel(title = stringResource(R.string.rules_places_city_level))
                NjSegmented(
                    segments = PLACE_LEVELS.map { NjSegment(stringResource(it.textRes())) },
                    selectedIndex = PLACE_LEVELS.indexOf(picker.level),
                    onSelect = { index -> PLACE_LEVELS.getOrNull(index)?.let(actions.onCityLevel) },
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(spacing.s)) {
            NjButton(
                text = stringResource(R.string.rules_places_cancel),
                onClick = actions.onCityCancel,
                style = NjButtonStyle.Tonal,
                enabled = !picker.saving,
                modifier = Modifier.weight(1f),
            )
            NjButton(
                text = stringResource(R.string.rules_places_save),
                onClick = actions.onCitySave,
                style = NjButtonStyle.Primary,
                enabled = picker.canSave,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** The results of the search, or the one line that says why there are none. */
@Composable
private fun CityResults(picker: CityPicker, actions: PlacesActions) {
    val colors = NjMastTheme.colors
    when {
        picker.loading -> NjEmptyLine(stringResource(R.string.rules_places_city_loading), icon = "hourglass_top")
        picker.unavailable -> NjEmptyLine(stringResource(R.string.rules_places_city_unavailable), icon = "cloud_off")
        !picker.searched -> Unit
        picker.results.isEmpty() -> NjEmptyLine(stringResource(R.string.rules_places_city_none), icon = "search")
        else -> Column(verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.xs)) {
            NjSectionLabel(
                title = stringResource(R.string.rules_places_city_results),
                aside = stringResource(R.string.rules_places_city_offline),
            )
            picker.results.forEach { city ->
                val selected = city == picker.selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (selected) colors.primaryContainer else colors.surface2, NjMastTheme.shapes.tile)
                        .clickable(enabled = !picker.saving) { actions.onCityPick(city) }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(city.name, style = NjMastTheme.type.rowTitle, color = if (selected) colors.primary else colors.text1)
                        Text(cityLine(city), style = NjMastTheme.type.rowSub, color = if (selected) colors.primary else colors.text2)
                    }
                    if (selected) NjSymbol("check", contentDescription = null, size = 22.dp, color = colors.primary)
                }
            }
        }
    }
}

/** "Telangana, India · 7.0 million". The population is left out when it is not known. */
@Composable
private fun cityLine(city: City): String {
    val where = listOf(city.region, city.country).filter { it.isNotBlank() }.joinToString(", ")
    if (city.population <= 0L) return where
    val people = when {
        city.population >= MILLION -> stringResource(R.string.rules_places_city_million, city.population / MILLION.toDouble())
        else -> stringResource(R.string.rules_places_city_thousand, (city.population / THOUSAND).toInt())
    }
    return stringResource(R.string.rules_places_city_line, where, people)
}

private const val MILLION = 1_000_000L
private const val THOUSAND = 1_000L

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaceEditorCard(editor: PlaceEditor, saving: Boolean, actions: PlacesActions) {
    val spacing = NjMastTheme.spacing
    NjCard(raised = true) {
        Column(verticalArrangement = Arrangement.spacedBy(spacing.s)) {
            val name = editor.name
                ?: editor.number?.let { stringResource(R.string.rules_places_item, it) }
                ?: stringResource(R.string.rules_places_editor_new)
            Text(text = name, style = NjMastTheme.type.cardTitle, color = NjMastTheme.colors.text1)
            if (editor.id == null) Note(stringResource(R.string.rules_places_editor_new_note))
            FieldLabel(stringResource(R.string.rules_places_editor_level))
            NjSegmented(
                segments = PLACE_LEVELS.map { NjSegment(stringResource(it.textRes())) },
                selectedIndex = PLACE_LEVELS.indexOf(editor.level),
                onSelect = { index -> PLACE_LEVELS.getOrNull(index)?.let(actions.onLevel) },
            )
            FieldLabel(stringResource(R.string.rules_places_editor_radius))
            NjChipRow(
                chips = PLACE_RADII_M.map { NjChipItem(radiusText(it), selected = it == editor.radiusM) },
                onChipClick = { index -> PLACE_RADII_M.getOrNull(index)?.let(actions.onRadius) },
            )
            if (editor.id != null) {
                val label = stringResource(R.string.rules_places_editor_enabled)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = label, style = NjMastTheme.type.body, color = NjMastTheme.colors.text1)
                    NjSwitch(
                        checked = editor.enabled,
                        onCheckedChange = actions.onEnabled,
                        enabled = !saving,
                        contentDescription = label,
                    )
                }
            }
            // The buttons wrap onto a second line at a large font, so no label breaks.
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing.s, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(spacing.s),
            ) {
                if (editor.id != null) {
                    NjButton(
                        text = stringResource(R.string.rules_places_delete),
                        onClick = { if (!saving) actions.onDelete() },
                        style = NjButtonStyle.Text,
                        compact = true,
                    )
                }
                NjButton(
                    text = stringResource(R.string.rules_places_cancel),
                    onClick = actions.onCancel,
                    style = NjButtonStyle.Secondary,
                    compact = true,
                )
                NjButton(
                    text = stringResource(R.string.rules_places_save),
                    onClick = { if (!saving) actions.onSave() },
                    compact = true,
                    enabled = !saving,
                )
            }
        }
    }
}

private const val METRES_PER_KM = 1_000

/** A length in metres as "500 m" or, for whole kilometres, "5 km". */
private fun radiusLabel(resources: Resources, metres: Int): String =
    if (metres >= METRES_PER_KM && metres % METRES_PER_KM == 0) {
        resources.getString(R.string.rules_places_radius_km, metres / METRES_PER_KM)
    } else {
        resources.getString(R.string.rules_places_radius_m, metres)
    }

@Composable
private fun radiusText(radiusM: Int): String = radiusLabel(LocalContext.current.resources, radiusM)

private fun Level.textRes(): Int = when (this) {
    Level.WATCH -> R.string.rules_places_level_watch
    Level.GUARD -> R.string.rules_places_level_guard
    Level.LOCKDOWN -> R.string.rules_places_level_lockdown
}

private fun PlacesNotice.textRes(): Int = when (this) {
    PlacesNotice.NOT_AVAILABLE_YET -> R.string.rules_places_not_available
    PlacesNotice.SAVED -> R.string.rules_places_saved
    PlacesNotice.DELETED -> R.string.rules_places_deleted
    PlacesNotice.NO_PERMISSION -> R.string.rules_places_no_permission
    PlacesNotice.NO_LOCATION -> R.string.rules_places_no_location
    PlacesNotice.FULL -> R.string.rules_places_full
    PlacesNotice.FAILED -> R.string.rules_places_failed
    PlacesNotice.NO_BOUNDARY -> R.string.rules_places_no_boundary
}

@Composable
private fun FieldLabel(text: String) {
    Text(text = text, style = NjMastTheme.type.eyebrow, color = NjMastTheme.colors.text3)
}

@Composable
private fun Note(text: String) {
    Text(
        text = text,
        style = NjMastTheme.type.sub,
        color = NjMastTheme.colors.text3,
        modifier = Modifier.padding(horizontal = NjMastTheme.spacing.xs),
    )
}
