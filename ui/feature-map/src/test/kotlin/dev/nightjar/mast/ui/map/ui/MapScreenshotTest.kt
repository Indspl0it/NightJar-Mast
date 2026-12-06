package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.core.api.read.NetTypeTime
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.fakes.RedesignSeed
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.map.vm.AddPlaceDraft
import dev.nightjar.mast.ui.map.vm.MapCell
import dev.nightjar.mast.ui.map.vm.MapCellDetail
import dev.nightjar.mast.ui.map.vm.MapContent
import dev.nightjar.mast.ui.map.vm.MapData
import dev.nightjar.mast.ui.map.vm.MapIncident
import dev.nightjar.mast.ui.map.vm.MapLayers
import dev.nightjar.mast.ui.map.vm.MapListTab
import dev.nightjar.mast.ui.map.vm.MapPanel
import dev.nightjar.mast.ui.map.vm.MapPlace
import dev.nightjar.mast.ui.map.vm.MapRange
import dev.nightjar.mast.ui.map.vm.MapSelection
import dev.nightjar.mast.ui.map.vm.MapUiState
import dev.nightjar.mast.ui.map.vm.PlaceSaveState
import java.time.LocalDate
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every state of the map screen, dark and light. A JVM render has no native map tiles, so a flat
 * stand-in with a street grid fills the map surface. The tiles, the system bars, the touch and the
 * motion need a device pass.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class MapScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private val here = ViewCamera(12.9000, 77.6000, 15)
    private val wide = ViewCamera(12.9000, 77.6000, 13)
    private val far = ViewCamera(12.9000, 77.6000, 12)

    // Fixed time: Saturday 2026-11-21 14:00 UTC.
    private val now = 1_795_269_600_000L

    private fun cell(id: Int, state: TowerState?, net: NetType, dLat: Double, dLon: Double, linked: Boolean = false) = MapCell(
        cellKey = "lte:001-01:1:$id",
        cellId = 1000L + id,
        plmn = if (id % 2 == 0) "405-840" else "404-90",
        netType = net,
        state = state,
        position = MapPosition(12.9 + dLat, 77.6 + dLon),
        rangeM = 800,
        placeName = null,
        linkedToIncident = linked,
        positionSource = if (id == 3) PositionSource.SIGNAL else PositionSource.DATABASE,
        uncertaintyM = 800,
        sim = SimSlot(id % 2),
        band = when (net) {
            NetType.NET_TYPE_NR_SA -> "n78"
            NetType.NET_TYPE_LTE -> "B3"
            else -> null
        },
        seenFromMs = now - (id * 40L + 20L) * 60_000L,
        seenToMs = if (id == 1) null else now - id * 30L * 60_000L,
        trustReason = when {
            linked -> TrustReason.LINKED_INCIDENT
            state == TowerState.KNOWN -> TrustReason.FAMILIAR
            state == TowerState.NEW -> TrustReason.NEW_CELL
            else -> TrustReason.NOT_SEEN
        },
        incidentType = if (linked) IncidentType.ENCRYPTION_OFF else null,
    )

    private val cells = listOf(
        cell(1, TowerState.KNOWN, NetType.NET_TYPE_LTE, 0.0030, -0.0040),
        cell(2, TowerState.KNOWN, NetType.NET_TYPE_NR_SA, -0.0020, 0.0050),
        cell(3, TowerState.NEW, NetType.NET_TYPE_LTE, 0.0060, 0.0030),
        cell(4, TowerState.UNTRUSTED, NetType.NET_TYPE_GSM, -0.0050, -0.0030, linked = true),
        cell(5, null, NetType.NET_TYPE_UMTS, 0.0005, 0.0010),
    )

    // One cell for each state of the known-towers list, and who set it.
    private val stateCells = listOf(
        cell(1, TowerState.NEW, NetType.NET_TYPE_LTE, 0.0030, -0.0040)
            .copy(stateSetBy = TowerStateSetter.APP, trustReason = TrustReason.NEW_CELL),
        cell(2, TowerState.KNOWN, NetType.NET_TYPE_NR_SA, -0.0020, 0.0050)
            .copy(stateSetBy = TowerStateSetter.APP, trustReason = TrustReason.FAMILIAR),
        cell(3, TowerState.KNOWN, NetType.NET_TYPE_LTE, 0.0060, 0.0030)
            .copy(stateSetBy = TowerStateSetter.USER, trustReason = TrustReason.USER_TRUSTED),
        cell(4, TowerState.SUSPECT, NetType.NET_TYPE_LTE, -0.0050, -0.0030, linked = true)
            .copy(stateSetBy = TowerStateSetter.APP, trustReason = TrustReason.SUSPECT_EVIDENCE),
        cell(5, TowerState.UNTRUSTED, NetType.NET_TYPE_GSM, 0.0005, 0.0010, linked = true)
            .copy(stateSetBy = TowerStateSetter.APP, trustReason = TrustReason.APP_UNTRUSTED),
        cell(6, TowerState.UNTRUSTED, NetType.NET_TYPE_UMTS, 0.0040, 0.0060)
            .copy(stateSetBy = TowerStateSetter.USER, trustReason = TrustReason.USER_UNTRUSTED),
    )

    private val incidents = listOf(
        MapIncident(11, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, now - 3_600_000L, MapPosition(12.8955, 77.5972), 40, IncidentPositionSource.PHONE_FIX),
        MapIncident(12, IncidentType.ENCRYPTION_OFF, Verdict.WORTH_A_LOOK, now - 90_000_000L, MapPosition(12.9040, 77.6050), null, IncidentPositionSource.CELL),
        MapIncident(13, IncidentType.NETWORK_DOWNGRADED, Verdict.INFO, now - 180_000_000L, MapPosition(12.9070, 77.5950), null, IncidentPositionSource.CELL),
    )

    private val places = listOf(
        MapPlace("Home", "Home", MapPosition(12.8990, 77.6040), 500, Level.GUARD),
        MapPlace("Office", "Office", MapPosition(12.9080, 77.6000), 250, Level.WATCH),
    )

    private fun pathPoints(): List<PathPoint> {
        val net = listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM, NetType.NET_TYPE_GSM)
        val enc = listOf(true, true, true, true, false, null)
        return net.indices.map { i ->
            PathPoint(
                atMs = now - 3_600_000L + i * 120_000L,
                lat = 12.8940 + i * 0.0025,
                lon = 77.5940 + i * 0.0022,
                netType = net[i],
                encrypted = enc[i],
            )
        }
    }

    private val hexes: List<HexCell> = listOf(
        RedesignSeed.hexCell(1L, 12.9000, 77.6000, listOf(NetTypeTime(NetType.NET_TYPE_LTE, 5 * 3_600_000L, SimSlot(0)), NetTypeTime(NetType.NET_TYPE_NR_SA, 3_600_000L, SimSlot(1)))),
        RedesignSeed.hexCell(2L, 12.9000, 77.6104, listOf(NetTypeTime(NetType.NET_TYPE_NR_SA, 2 * 3_600_000L, SimSlot(0)))),
        RedesignSeed.hexCell(3L, 12.9090, 77.6052, listOf(NetTypeTime(NetType.NET_TYPE_GSM, 900_000L, SimSlot(0)))),
        RedesignSeed.hexCell(4L, 12.8910, 77.6052, listOf(NetTypeTime(NetType.NET_TYPE_UMTS, 1_800_000L, SimSlot(0)))),
    )

    private fun data(
        withHexes: Boolean = false,
        locationAvailable: Boolean = true,
        partial: Boolean = false,
        thinned: Boolean = false,
        withoutPosition: Int = 0,
        history: List<MapCell> = emptyList(),
        cellList: List<MapCell> = cells,
    ) = MapData(
        cells = cellList,
        incidents = incidents,
        places = places,
        path = if (withHexes) emptyList() else pathPoints(),
        pathThinned = thinned,
        hexes = if (withHexes) hexes else emptyList(),
        hexesThinned = false,
        locationAvailable = locationAvailable,
        withoutPosition = withoutPosition,
        partial = partial,
        history = history,
    )

    private val emptyData = MapData(emptyList(), emptyList(), emptyList(), emptyList(), false, emptyList(), false, true, 0, false)

    private fun ready(
        data: MapData = data(),
        range: MapRange = MapRange.WEEK,
        sheet: MapSheetHeight = MapSheetHeight.Peek,
        tab: MapListTab = MapListTab.CELLS,
        selection: MapSelection = MapSelection.None,
        panel: MapPanel = MapPanel.NONE,
        addPlace: AddPlaceDraft? = null,
        sim: SimSlot? = null,
        check: CheckKind? = null,
        layers: MapLayers = MapLayers(history = false),
        status: MapDataStatus? = null,
    ) = MapUiState(
        range = range,
        sim = sim,
        check = check,
        layers = layers,
        tab = tab,
        sheet = sheet,
        panel = panel,
        selection = selection,
        addPlace = addPlace,
        content = MapContent.Ready(data),
        dataStatus = status,
    )

    private fun weekDetail(key: String, firstAgoMin: Long, lastAgoMin: Long, uses: List<Int>): MapCellDetail {
        val today = LocalDate.of(2026, 11, 21)
        return MapCellDetail(
            cellKey = key,
            firstSeenMs = now - firstAgoMin * 60_000L,
            lastSeenMs = now - lastAgoMin * 60_000L,
            days = (6 downTo 0).map { today.minusDays(it.toLong()) },
            usesPerDay = uses,
        )
    }

    private fun monthDetail(key: String): MapCellDetail {
        val today = LocalDate.of(2026, 11, 21)
        return MapCellDetail(
            cellKey = key,
            firstSeenMs = now - 29L * 86_400_000L,
            lastSeenMs = now - 120_000L,
            days = (29 downTo 0).map { today.minusDays(it.toLong()) },
            usesPerDay = List(30) { day -> if (day % 3 == 0) 0 else (day % 5) + 1 },
        )
    }

    private val actions = MapScreenActions(
        onRange = {}, onTab = {}, onSheet = {}, onPinCell = {}, onListCell = {}, onPinIncident = {}, onListIncident = {},
        onPinPlace = {}, onListPlace = {}, onHex = {}, onClearSelection = {}, onClearCheck = {}, onOpenCell = {},
        onOpenIncident = {}, onOpenLayers = {}, onLayers = {}, onClosePanel = {}, onAddPlace = {}, onPlaceName = {},
        onPlaceLevel = {}, onPlaceRadius = {}, onSavePlace = {}, onAllowLocation = {}, onLocate = {}, onPan = {},
        onSettled = {},
    )

    private val user = MapUser(MapPosition(12.9010, 77.5990), 35.0)

    /** A flat stand-in for the base map: a street grid, so the layers have something to sit on. */
    @Composable
    private fun FakeSurface() {
        val ground = Color.Transparent
        Box(Modifier.fillMaxSize().background(ground)) {
            Canvas(Modifier.fillMaxSize()) {
                val step = 64.dp.toPx()
                var x = 0f
                while (x < size.width) {
                    drawLine(Color.Gray.copy(alpha = 0.25f), Offset(x, 0f), Offset(x, size.height), 3.dp.toPx())
                    x += step
                }
                var y = 0f
                while (y < size.height) {
                    drawLine(Color.Gray.copy(alpha = 0.25f), Offset(0f, y), Offset(size.width, y), 3.dp.toPx())
                    y += step * 1.3f
                }
            }
        }
    }

    private fun golden(
        name: String,
        state: MapUiState,
        camera: ViewCamera? = here,
        user: MapUser? = this.user,
        following: Boolean = false,
        note: String? = null,
    ) = screenshots.njScreenshot(name, height = 800.dp) {
        MapScreen(
            state = state,
            user = user,
            following = following,
            camera = { camera },
            onCamera = {},
            actions = actions,
            mapNote = note,
            mapSurface = { _, _ -> FakeSurface() },
        )
    }

    // ----- Sheet heights.

    @Test fun peek() = golden("map_peek", ready())

    @Test fun peekDay() = golden("map_peek_day", ready(range = MapRange.DAY))

    @Test fun halfCells() = golden("map_half_cells", ready(sheet = MapSheetHeight.Half))

    @Test fun halfIncidents() = golden("map_half_incidents", ready(sheet = MapSheetHeight.Half, tab = MapListTab.INCIDENTS))

    @Test fun halfPlaces() = golden("map_half_places", ready(sheet = MapSheetHeight.Half, tab = MapListTab.PLACES))

    @Test fun fullCells() = golden("map_full_cells", ready(sheet = MapSheetHeight.Full))

    @Test fun fullIncidents() = golden("map_full_incidents", ready(sheet = MapSheetHeight.Full, tab = MapListTab.INCIDENTS))

    // ----- The state of each tower: new, known, suspect and untrusted, set by the app or by the user.

    @Test fun towerStatesOnTheMap() = golden(
        "map_tower_states",
        ready(data = data(cellList = stateCells), sheet = MapSheetHeight.Peek),
    )

    @Test fun towerStatesInTheList() = golden(
        "map_tower_states_list",
        ready(data = data(cellList = stateCells), sheet = MapSheetHeight.Full),
    )

    @Test fun selectedSuspectCell() = golden(
        "map_selected_cell_suspect",
        ready(data = data(cellList = stateCells), sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:4"))
            .copy(cellDetail = weekDetail("lte:001-01:1:4", firstAgoMin = 9 * 24 * 60, lastAgoMin = 3, uses = listOf(1, 2, 0, 3, 1, 0, 2))),
    )

    @Test fun selectedUntrustedCellMarkedByTheApp() = golden(
        "map_selected_cell_untrusted_by_app",
        ready(data = data(cellList = stateCells), sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:5"))
            .copy(cellDetail = weekDetail("lte:001-01:1:5", firstAgoMin = 3 * 24 * 60, lastAgoMin = 5, uses = listOf(0, 0, 0, 0, 1, 2, 1))),
    )

    @Test fun selectedKnownCellMarkedByYou() = golden(
        "map_selected_cell_known_by_you",
        ready(data = data(cellList = stateCells), sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:3"))
            .copy(cellDetail = weekDetail("lte:001-01:1:3", firstAgoMin = 24 * 60, lastAgoMin = 30, uses = listOf(0, 0, 0, 0, 0, 1, 1))),
    )

    // ----- Selection.

    @Test fun selectedUntrustedCell() = golden(
        "map_selected_cell_untrusted",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:4"))
            .copy(cellDetail = weekDetail("lte:001-01:1:4", firstAgoMin = 5, lastAgoMin = 3, uses = listOf(0, 0, 0, 0, 0, 0, 1))),
    )

    @Test fun selectedKnownCell() = golden(
        "map_selected_cell_known",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:1"))
            .copy(cellDetail = weekDetail("lte:001-01:1:1", firstAgoMin = 40 * 24 * 60, lastAgoMin = 2, uses = listOf(3, 5, 2, 4, 6, 1, 4))),
    )

    /** A cell that is selected while its history still loads: the sightings read "Not known". */
    @Test fun selectedCellHistoryLoading() = golden(
        "map_selected_cell_history_loading",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:1")),
    )

    @Test fun selectedCellMonth() = golden(
        "map_selected_cell_month",
        ready(range = MapRange.MONTH, sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:1"))
            .copy(cellDetail = monthDetail("lte:001-01:1:1")),
    )

    @Test fun selectedNewCell() = golden(
        "map_selected_cell_new",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Cell("lte:001-01:1:3")),
    )

    @Test fun selectedIncident() = golden(
        "map_selected_incident",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Incident(11)),
    )

    @Test fun selectedPlace() = golden(
        "map_selected_place",
        ready(sheet = MapSheetHeight.Half, selection = MapSelection.Place("Home")),
    )

    // ----- Month hexes.

    @Test fun monthHexes() = golden(
        "map_month_hexes",
        ready(data = data(withHexes = true), range = MapRange.MONTH),
        camera = wide,
    )

    @Test fun monthSelectedHexWithTwoSims() = golden(
        "map_month_hex_selected",
        ready(
            data = data(withHexes = true),
            range = MapRange.MONTH,
            sheet = MapSheetHeight.Half,
            selection = MapSelection.Hex(1L),
        ),
        camera = wide,
    )

    // ----- Clusters, history, filters.

    @Test fun clustersWhenZoomedOut() = golden("map_clusters", ready(sheet = MapSheetHeight.Half), camera = far)

    @Test fun historyRings() = golden(
        "map_history",
        ready(
            data = data(history = listOf(cell(21, TowerState.KNOWN, NetType.NET_TYPE_LTE, -0.0040, 0.0020), cell(22, TowerState.KNOWN, NetType.NET_TYPE_LTE, 0.0020, 0.0060))),
            layers = MapLayers(history = true),
        ),
    )

    @Test fun layersOff() = golden(
        "map_layers_off",
        ready(layers = MapLayers(cells = false, path = false, incidents = false, places = false, history = false)),
    )

    @Test fun simAndCheckFilter() = golden(
        "map_sim_check_filter",
        ready(sheet = MapSheetHeight.Half, sim = SimSlot(1), check = CheckKind.ENCRYPTION, tab = MapListTab.INCIDENTS),
    )

    @Test fun following() = golden("map_following", ready(), following = true)

    @Test fun noFixNoUserDot() = golden("map_no_user", ready(), user = null)

    // ----- Sheets over the map.

    @Test fun layersSheet() = golden("map_layers_sheet", ready(panel = MapPanel.LAYERS))

    @Test fun addPlaceIdle() = golden(
        "map_add_place_idle",
        ready(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(MapPosition(12.9, 77.6))),
    )

    @Test fun addPlaceFilled() = golden(
        "map_add_place_filled",
        ready(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(MapPosition(12.9, 77.6), "Home", Level.LOCKDOWN, 1_000)),
    )

    @Test fun addPlaceSaving() = golden(
        "map_add_place_saving",
        ready(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(MapPosition(12.9, 77.6), "Home", save = PlaceSaveState.SAVING)),
    )

    @Test fun addPlaceFull() = golden(
        "map_add_place_full",
        ready(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(MapPosition(12.9, 77.6), "Home", save = PlaceSaveState.FULL)),
    )

    @Test fun addPlaceFailed() = golden(
        "map_add_place_failed",
        ready(panel = MapPanel.ADD_PLACE, addPlace = AddPlaceDraft(MapPosition(12.9, 77.6), "Home", save = PlaceSaveState.FAILED)),
    )

    // ----- Data states.

    @Test fun locationOff() = golden(
        "map_location_off",
        ready(data = data(locationAvailable = false), sheet = MapSheetHeight.Half),
        user = null,
    )

    @Test fun noData() = golden("map_no_data", ready(data = emptyData, sheet = MapSheetHeight.Half), camera = null, user = null)

    @Test fun noDataPeek() = golden("map_no_data_peek", ready(data = emptyData), camera = null, user = null)

    @Test fun loading() = golden(
        "map_loading",
        MapUiState(sheet = MapSheetHeight.Half, content = MapContent.Loading),
        camera = null,
        user = null,
    )

    @Test fun unavailable() = golden(
        "map_unavailable",
        MapUiState(sheet = MapSheetHeight.Half, content = MapContent.Unavailable),
        camera = null,
        user = null,
    )

    @Test fun partialAndThinned() = golden(
        "map_limits",
        ready(data = data(partial = true, thinned = true, withoutPosition = 2), sheet = MapSheetHeight.Half, tab = MapListTab.PLACES),
    )

    // ----- Map data status lines.

    @Test fun dataNotDownloadedOnline() = golden(
        "map_data_not_downloaded_online",
        ready(sheet = MapSheetHeight.Half, status = MapDataStatus.NotDownloaded(online = true)),
    )

    @Test fun dataNotDownloadedOffline() = golden(
        "map_data_not_downloaded_offline",
        ready(sheet = MapSheetHeight.Half, status = MapDataStatus.NotDownloaded(online = false)),
    )

    @Test fun dataDownloading() = golden(
        "map_data_downloading",
        ready(sheet = MapSheetHeight.Half, status = MapDataStatus.Downloading("Karnataka", 42)),
    )

    @Test fun dataNeedsStorage() = golden(
        "map_data_needs_storage",
        ready(sheet = MapSheetHeight.Half, status = MapDataStatus.NeedsStorage(850_000_000L)),
    )

    @Test fun dataUnavailable() = golden(
        "map_data_unavailable",
        ready(sheet = MapSheetHeight.Half, status = MapDataStatus.Unavailable),
    )

    @Test fun dataFromTheBaseMapNote() = golden(
        "map_data_base_map_note",
        ready(sheet = MapSheetHeight.Half),
        note = "No map tiles for this area yet.",
    )
}
