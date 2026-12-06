package dev.nightjar.mast.ui.map.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.HexLayer
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapDataStatusFeed
import dev.nightjar.mast.core.api.read.MapPath
import dev.nightjar.mast.core.api.read.MapPathReader
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.MapTower
import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.PositionedIncidentReader
import dev.nightjar.mast.core.api.read.PositionedIncidents
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TowerFilter
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerReader
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import java.time.Instant
import java.time.LocalDate
import java.util.Optional
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The state of the map tab: the cells, the path or hex cells, the incidents and the places of the
 * chosen range, with the selection, the sheet and the layer switches.
 *
 * Everything comes from this phone's own history. When no cell reader is bound on this build, or it
 * fails, the content is [MapContent.Unavailable]; the screen never invents a cell. A failed path,
 * incident or place read leaves its layer empty and sets [MapData.partial].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class MapViewModel @Inject constructor(
    towerReader: Optional<TowerReader>,
    private val pathReader: MapPathReader,
    private val incidentReader: PositionedIncidentReader,
    private val placeReader: PlaceReader,
    dataStatus: Optional<MapDataStatusFeed>,
    placeWriter: Optional<MapPlaceWriter>,
    private val layerStore: MapLayerStore,
    private val clock: MapClock,
    @DefaultDispatcher private val dispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
) : ViewModel() {
    private val towers: TowerReader? = towerReader.orElse(null)
    private val statusFeed: MapDataStatusFeed? = dataStatus.orElse(null)
    private val writer: MapPlaceWriter? = placeWriter.orElse(null)

    /** Everything the user drives. The data of the range joins it in [uiState]. */
    private val local = MutableStateFlow(MapUiState())
    private var layersTouched = false
    private var focusToken = 0L
    private var pendingRouteFocus: MapSelection? = null

    init {
        viewModelScope.launch {
            val saved = layerStore.load()
            // A switch that the user flipped before the saved layers came back wins.
            if (!layersTouched) local.update { it.copy(layers = saved) }
        }
    }

    /** What a read depends on. [day] is the local date of the read; null in the user-driven part. */
    private data class Key(
        val range: MapRange,
        val sim: SimSlot?,
        val check: CheckKind?,
        val history: Boolean,
        val day: LocalDate? = null,
    )

    /** A read of the range, tagged with the key it answers, so the screen never pairs it with another range. */
    private class Keyed(val key: Key, val content: MapContent)

    private fun keyOf(state: MapUiState) = Key(state.range, state.sim, state.check, state.layers.history)

    private fun today(): LocalDate = Instant.ofEpochMilli(clock.nowMillis()).atZone(clock.zone()).toLocalDate()

    /**
     * The local date, again at each date change event of [MapClock.dateChanges] (the system midnight
     * roll-over, a clock set, a zone change). A map left open past midnight moves its range to the new day.
     */
    private val day: Flow<LocalDate> = clock.dateChanges()
        .map { today() }
        .onStart { emit(today()) }
        .distinctUntilChanged()

    private val content: Flow<Keyed> = combine(local.map { keyOf(it) }.distinctUntilChanged(), day) { key, date ->
        key.copy(day = date)
    }
        .distinctUntilChanged()
        .flatMapLatest { key -> load(key).map { Keyed(key, it) } }
        // The mapping of the reads and the build of the screen data run off the main thread. The
        // route focus below changes view model state, so it stays on the collector.
        .flowOn(dispatcher)
        .onEach { resolveRouteFocus(it.key, it.content) }

    private val status: Flow<MapDataStatus?> = (statusFeed?.status() ?: emptyFlow())
        .map<MapDataStatus, MapDataStatus?> { it }
        .catch { emit(null) }
        .onStart { emit(null) }

    /**
     * The history of the selected cell: read only while a cell is selected, again when the range
     * changes. A failed read gives null, and the card then shows the facts it has.
     */
    private val cellDetail: Flow<MapCellDetail?> = local
        .map { state -> (state.selection as? MapSelection.Cell)?.cellKey?.let { it to state.range } }
        .distinctUntilChanged()
        .flatMapLatest { key ->
            val reader = towers
            if (key == null || reader == null || !CellKeys.isValid(key.first)) {
                flowOf(null)
            } else {
                val span = spanOf(key.second)
                val zone = clock.zone()
                reader.tower(key.first)
                    .map<TowerDetail?, MapCellDetail?> { detail -> detail?.let { cellDetailOf(it, span, zone) } }
                    .onStart { emit(null) }
                    .catch { e ->
                        NjLog.w(TAG, "The history of the selected cell could not be read.", e)
                        emit(null)
                    }
            }
        }

    /** The one state of the screen. */
    val uiState: StateFlow<MapUiState> = combine(local, content, status, cellDetail) { state, read, dataStatus, detail ->
        // Data of another range or filter never shows under the new choice: it reads as loading until the new read lands.
        // A new day keeps the old read on screen until the read of the new day lands.
        val data = if (read.key.copy(day = null) == keyOf(state)) read.content else MapContent.Loading
        state.copy(content = data, dataStatus = dataStatus, cellDetail = detail)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MapUiState())

    // ----- Route and range.

    /** Applies the route: the range, the SIM, the check family and the cell or incident to open. */
    fun onRoute(route: Route.Map) {
        val cellKey = route.focusCellKey
        val incidentId = route.focusIncidentId
        pendingRouteFocus = when {
            cellKey != null -> MapSelection.Cell(cellKey)
            incidentId != null -> MapSelection.Incident(incidentId)
            else -> null
        }
        local.update {
            it.copy(
                range = MapRange.fromRoute(route.range),
                sim = route.sim,
                check = route.checkId?.let(CheckKind::fromKey),
                pickingPlace = route.pickPlace,
                selection = pendingRouteFocus ?: MapSelection.None,
                sheet = if (pendingRouteFocus != null) MapSheetHeight.Half else it.sheet,
            )
        }
        // The range may already be read: then no new read comes, so the focus resolves against the data at hand.
        val data = lastData
        if (data != null && lastKey == keyOf(local.value)) resolveRouteFocus(lastKey, MapContent.Ready(data))
    }

    /** Chooses the range. The selection stays only when it still applies in the new range. */
    fun selectRange(range: MapRange) {
        local.update { it.copy(range = range, selection = MapSelection.None) }
    }

    /** Shows the incidents of all check families again. */
    fun clearCheckFilter() {
        local.update { it.copy(check = null) }
    }

    // ----- Sheet, tabs and selection.

    /** Sets the height of the sheet. */
    fun setSheet(height: MapSheetHeight) {
        local.update { it.copy(sheet = height) }
    }

    /** Chooses the list of the sheet. */
    fun selectTab(tab: MapListTab) {
        local.update { it.copy(tab = tab) }
    }

    /** Selects a cell. From the list ([focus] true) the map moves to it. */
    fun selectCell(cellKey: String, focus: Boolean = false) = select(MapSelection.Cell(cellKey), focus)

    /** Selects an incident. From the list ([focus] true) the map moves to it. */
    fun selectIncident(id: Long, focus: Boolean = false) = select(MapSelection.Incident(id), focus)

    /** Selects a place. From the list ([focus] true) the map moves to it. */
    fun selectPlace(id: String, focus: Boolean = false) = select(MapSelection.Place(id), focus)

    /** Selects a hex cell of the month layer. */
    fun selectHex(gridIndex: Long) = select(MapSelection.Hex(gridIndex), focus = false)

    /** Clears the selection and returns the sheet to the peek height. */
    fun clearSelection() {
        local.update { it.copy(selection = MapSelection.None, sheet = MapSheetHeight.Peek) }
    }

    private fun select(selection: MapSelection, focus: Boolean) {
        val target = if (focus) positionOf(selection) else null
        if (target != null) focusToken++
        local.update {
            it.copy(
                selection = selection,
                sheet = if (it.sheet == MapSheetHeight.Peek) MapSheetHeight.Half else it.sheet,
                focus = if (target != null) MapFocus(target, focusToken) else it.focus,
            )
        }
    }

    private fun positionOf(selection: MapSelection): MapPosition? {
        val data = lastData ?: return null
        return when (selection) {
            is MapSelection.Cell -> data.cells.firstOrNull { it.cellKey == selection.cellKey }?.position
            is MapSelection.Incident -> data.incidents.firstOrNull { it.id == selection.id }?.position
            is MapSelection.Place -> data.places.firstOrNull { it.id == selection.id }?.position
            is MapSelection.Hex -> data.hexes.firstOrNull { it.gridIndex == selection.gridIndex }?.centre
            MapSelection.None -> null
        }
    }

    /** Moves the map to [position] (for the locate button when a position is known). */
    fun focusOn(position: MapPosition) {
        focusToken++
        local.update { it.copy(focus = MapFocus(position, focusToken)) }
    }

    // ----- Layers.

    /** Changes the layer switches and saves them. */
    fun updateLayers(change: (MapLayers) -> MapLayers) {
        layersTouched = true
        val next = change(local.value.layers)
        local.update { it.copy(layers = next) }
        viewModelScope.launch { layerStore.save(next) }
    }

    /** Opens the layers sheet. */
    fun openLayers() {
        local.update { it.copy(panel = MapPanel.LAYERS) }
    }

    /** Closes the layers sheet or the add-place sheet. */
    fun closePanel() {
        local.update { it.copy(panel = MapPanel.NONE, addPlace = null) }
    }

    // ----- Add place.

    /** Opens the add-place sheet for the point [at] that the user pressed. */
    fun startAddPlace(at: MapPosition) {
        local.update { it.copy(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(at), pickingPlace = false) }
    }

    /** Sets the name of the new place. */
    fun setPlaceName(name: String) = editDraft { it.copy(name = name.take(MAX_NAME), save = PlaceSaveState.IDLE) }

    /** Sets the level of the new place. */
    fun setPlaceLevel(level: Level) = editDraft { it.copy(level = level) }

    /** Sets the radius of the new place in metres. */
    fun setPlaceRadius(radiusM: Int) = editDraft { it.copy(radiusM = radiusM) }

    private fun editDraft(change: (AddPlaceDraft) -> AddPlaceDraft) {
        local.update { state -> state.addPlace?.let { state.copy(addPlace = change(it)) } ?: state }
    }

    /** Saves the new place. The sheet closes when the store saved it. */
    fun savePlace() {
        val draft = local.value.addPlace ?: return
        if (!draft.canSave) return
        val target = writer
        if (target == null) {
            editDraft { it.copy(save = PlaceSaveState.FAILED) }
            return
        }
        editDraft { it.copy(save = PlaceSaveState.SAVING) }
        viewModelScope.launch {
            val result = try {
                target.add(draft.name.trim(), draft.at, draft.level, draft.radiusM)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                PlaceWriteResult.Failed
            }
            when (result) {
                is PlaceWriteResult.Saved -> local.update {
                    it.copy(
                        panel = MapPanel.NONE,
                        addPlace = null,
                        selection = MapSelection.Place(result.id),
                        sheet = MapSheetHeight.Half,
                    )
                }
                PlaceWriteResult.Full -> editDraft { it.copy(save = PlaceSaveState.FULL) }
                PlaceWriteResult.Failed -> editDraft { it.copy(save = PlaceSaveState.FAILED) }
            }
        }
    }

    // ----- Data.

    private var lastData: MapData? = null
    private var lastKey: Key? = null

    private fun resolveRouteFocus(key: Key?, content: MapContent) {
        if (content is MapContent.Ready) {
            lastData = content.data
            // Kept without the day: a route compares it with the user-driven key.
            lastKey = key?.copy(day = null)
        }
        val target = pendingRouteFocus ?: return
        if (content !is MapContent.Ready) return
        // The first read of the range decides: a cell that is not in it gives no camera move.
        pendingRouteFocus = null
        val position = when (target) {
            is MapSelection.Cell -> content.data.cells.firstOrNull { it.cellKey == target.cellKey }?.position
            is MapSelection.Incident -> content.data.incidents.firstOrNull { it.id == target.id }?.position
            else -> null
        } ?: return
        focusToken++
        local.update { it.copy(focus = MapFocus(position, focusToken)) }
    }

    private fun load(key: Key): Flow<MapContent> {
        val reader = towers ?: return flowOf(MapContent.Unavailable)
        val span = spanOf(key.range, key.day ?: today())
        val cells = reader.towers(TowerFilter.ALL, span).map { list -> list.map(::toCell) }
        val before: Flow<List<MapCell>?> = if (key.history && span.startMs > 0) {
            reader.towers(TowerFilter.ALL, TimeSpan(0, span.startMs)).map { list -> list.map(::toCell) }.guarded()
        } else {
            flowOf(emptyList())
        }
        val path: Flow<MapPath?> = if (key.range.showsHexes) {
            flowOf(MapPath(span, emptyList()))
        } else {
            pathReader.path(span, key.sim).guarded()
        }
        val hexes: Flow<HexLayer?> = if (key.range.showsHexes) {
            pathReader.hexes(span, key.sim).guarded()
        } else {
            flowOf(HexLayer(cells = emptyList()))
        }
        val incidents: Flow<PositionedIncidents?> = incidentReader.incidents(span).guarded()
        val places: Flow<List<PlaceSummary>?> = placeReader.places().guarded()
        val first = combine(cells.guarded(), before, path, hexes, incidents) { c, b, p, h, i ->
            Partial(c, b, p, h, i)
        }
        return combine(first, places) { f, pl -> build(f, pl, key) }
            .onStart { emit(MapContent.Loading) }
    }

    private class Partial(
        val cells: List<MapCell>?,
        val before: List<MapCell>?,
        val path: MapPath?,
        val hexes: HexLayer?,
        val incidents: PositionedIncidents?,
    )

    private fun build(first: Partial, places: List<PlaceSummary>?, key: Key): MapContent {
        val cells = first.cells ?: return MapContent.Unavailable
        val partial = first.before == null || first.path == null || first.hexes == null ||
            first.incidents == null || places == null
        val shown = cells.mapTo(HashSet()) { it.cellKey }
        // The reader gives the family by the Status rule (strongest finding); the type is the fallback.
        val incidents = first.incidents?.incidents.orEmpty()
            .filter { key.check == null || (it.family ?: checkKindOf(IncidentType.fromKey(it.kind))) == key.check }
            .map { MapIncident(it.incidentId, IncidentType.fromKey(it.kind), it.verdict, it.openedMs, it.position, it.accuracyM, it.source) }
        return MapContent.Ready(
            MapData(
                cells = cells,
                incidents = incidents,
                places = places.orEmpty().map {
                    MapPlace(it.placeId, it.name, MapPosition(it.lat, it.lon), it.radiusM, it.level, it.outline)
                },
                path = first.path?.points.orEmpty(),
                pathThinned = first.path?.thinned == true,
                hexes = first.hexes?.cells.orEmpty(),
                hexesThinned = first.hexes?.thinned == true,
                locationAvailable = first.path?.locationAvailable != false,
                withoutPosition = first.incidents?.withoutPosition ?: 0,
                partial = partial,
                history = first.before.orEmpty().filter { it.cellKey !in shown },
            ),
        )
    }

    /** The value of a read, or null when the read failed (logged once). Cancellation passes through. */
    private fun <T> Flow<T>.guarded(): Flow<T?> = map<T, T?> { it }.catch { e ->
        NjLog.w(TAG, "A map layer could not be read. The other layers still show.", e)
        emit(null)
    }

    /** The span of [range] ending on [lastDay]: from local midnight of the first day to the next local midnight. */
    private fun spanOf(range: MapRange, lastDay: LocalDate = today()): TimeSpan {
        val zone = clock.zone()
        val start = lastDay.minusDays(range.days - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = lastDay.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return TimeSpan(start, end)
    }

    private fun toCell(tower: MapTower): MapCell {
        val proto = CellKeys.toProto(tower.tower.cellKey)
        val plmn = proto?.takeIf { it.mcc.isNotBlank() && it.mnc.isNotBlank() }?.let { "${it.mcc}-${it.mnc}" }
        return MapCell(
            cellKey = tower.tower.cellKey,
            cellId = proto?.cell_id?.takeIf { it > 0 },
            plmn = plmn,
            netType = tower.tower.netType,
            position = tower.lat?.let { lat -> tower.lon?.let { lon -> MapPosition(lat, lon) } },
            rangeM = tower.rangeM,
            placeName = tower.tower.placeName,
            linkedToIncident = tower.linkedToIncident,
            positionSource = tower.positionSource,
            uncertaintyM = tower.positionUncertaintyM,
            sim = tower.sim,
            band = tower.band,
            seenFromMs = tower.seenFromMs,
            seenToMs = tower.seenToMs,
            trustReason = tower.trustReason,
            incidentType = tower.incidentType,
            state = tower.tower.state,
            stateSetBy = tower.tower.stateSetBy,
        )
    }

    private companion object {
        const val TAG = "MapViewModel"
        const val STOP_TIMEOUT_MS = 5_000L
        const val MAX_NAME = 40
    }
}

/** The check family of an incident type, as the Timeline and Status group them. Null has no family. */
internal fun checkKindOf(type: IncidentType?): CheckKind? = when (type) {
    IncidentType.ENCRYPTION_OFF -> CheckKind.ENCRYPTION
    IncidentType.FORCED_2G, IncidentType.NETWORK_DOWNGRADED -> CheckKind.NETWORK_TYPE
    IncidentType.SIM_ID_REQUESTED -> CheckKind.IDENTITY_REQUESTS
    IncidentType.LOCATION_REQUESTED -> CheckKind.LOCATION_REQUESTS
    IncidentType.UNTRUSTED_TOWER -> CheckKind.CELL_IDENTITY
    IncidentType.SERVICE_DROPPED, IncidentType.LOCKED_OUT -> CheckKind.SERVICE
    IncidentType.SIM_COMMAND -> CheckKind.SIM
    IncidentType.FORWARDING_CHANGED -> CheckKind.CALL_FORWARDING
    IncidentType.MODEM_CRASHED -> CheckKind.MODEM
    IncidentType.DEVICE_INTEGRITY, null -> null
}
