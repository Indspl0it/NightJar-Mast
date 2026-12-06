package dev.nightjar.mast.ui.map.vm

import androidx.compose.runtime.Immutable
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.IncidentPositionSource
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import nightjar.contract.v1.NetType

/**
 * The range of the map: one day, one week or one month. A month shows hex cells and no path.
 *
 * @property routeValue The value in the route.
 * @property days The number of days, counted back from today.
 */
enum class MapRange(val routeValue: String, val days: Int) {
    DAY(RouteRanges.DAY, 1),
    WEEK(RouteRanges.WEEK, 7),
    MONTH(RouteRanges.MONTH, 30),
    ;

    /** True when the range shows the hex layer in place of the path. */
    val showsHexes: Boolean
        get() = this == MONTH

    companion object {
        /** The range of a route value. An unknown value gives the week. */
        fun fromRoute(value: String?): MapRange = entries.firstOrNull { it.routeValue == value } ?: WEEK
    }
}

/** The list that the sheet shows. */
enum class MapListTab { CELLS, INCIDENTS, PLACES }

/** The sheet above the map: none, the layers sheet or the sheet that adds a place. */
enum class MapPanel { NONE, LAYERS, ADD_PLACE }

/**
 * The layers that the user switches. The choice stays on the phone for the next visit.
 *
 * @property cells Pins for the cells that the phone used in the range.
 * @property path The path of the phone, coloured by network type. Not shown for a month.
 * @property incidents A mark where each incident started.
 * @property places Dashed outlines for the places of the user.
 * @property history Cells that the phone saw before the range, as small rings.
 */
@Immutable
data class MapLayers(
    val cells: Boolean = true,
    val path: Boolean = true,
    val incidents: Boolean = true,
    val places: Boolean = true,
    val history: Boolean = false,
)

/**
 * One cell on the map.
 *
 * @property cellKey The canonical cell key, for the cell route.
 * @property cellId The cell ID, or null when the key has none.
 * @property plmn The carrier code as "mcc-mnc", or null.
 * @property netType The network type of the cell.
 * @property position The position to draw, or null when the phone has none. When [positionSource] is
 *   not [PositionSource.DATABASE] it is an estimate and the screen never presents it as known.
 * @property rangeM The range of the position in metres, or null.
 * @property placeName The name of a saved place at the cell, or null.
 * @property linkedToIncident True when an incident names the cell.
 * @property sim The SIM that first used the cell in the range, or null.
 * @property band The band as the radio reported it, or null.
 * @property seenFromMs When the phone first used the cell in the range, or null.
 * @property seenToMs When the phone last used the cell, or null when not known.
 * @property trustReason Why the cell has its state, or null when not known.
 * @property incidentType The type of the incident that names the cell, or null.
 * @property state The state of the cell in the list of known towers, or null when the reader gave none.
 * @property stateSetBy Who set [state]: the user with an own mark, else the app. Null with [state].
 */
@Immutable
data class MapCell(
    val cellKey: String,
    val cellId: Long?,
    val plmn: String?,
    val netType: NetType,
    val position: MapPosition?,
    val rangeM: Int?,
    val placeName: String?,
    val linkedToIncident: Boolean,
    val positionSource: PositionSource? = null,
    val uncertaintyM: Int? = null,
    val sim: SimSlot? = null,
    val band: String? = null,
    val seenFromMs: Long? = null,
    val seenToMs: Long? = null,
    val trustReason: TrustReason? = null,
    val incidentType: IncidentType? = null,
    val state: TowerState? = null,
    val stateSetBy: TowerStateSetter? = null,
) {
    /** True when [position] is an estimate. */
    val positionIsEstimate: Boolean
        get() = positionSource != null && positionSource != PositionSource.DATABASE
}

/**
 * One incident with a position.
 *
 * @property type The incident type, or null for a key that this build does not know.
 */
@Immutable
data class MapIncident(
    val id: Long,
    val type: IncidentType?,
    val verdict: Verdict,
    val openedMs: Long,
    val position: MapPosition,
    val accuracyM: Int?,
    val source: IncidentPositionSource,
)

/** One place of the user. */
@Immutable
data class MapPlace(
    val id: String,
    val name: String,
    val position: MapPosition,
    val radiusM: Int,
    val level: Level?,
    val outline: List<MapPosition> = emptyList(),
)

/** What the user selected on the map or in the list. */
sealed interface MapSelection {
    /** Nothing is selected. */
    data object None : MapSelection

    /** A cell, by cell key. */
    data class Cell(val cellKey: String) : MapSelection

    /** An incident, by ID. */
    data class Incident(val id: Long) : MapSelection

    /** A place, by ID. */
    data class Place(val id: String) : MapSelection

    /** A hex cell of the month layer, by grid index. */
    data class Hex(val gridIndex: Long) : MapSelection
}

/**
 * The data of the map for the range.
 *
 * @property path The path points, oldest first. Empty for a month and when the location is off.
 * @property hexes The hex cells of the month layer. Empty for a day and a week.
 * @property locationAvailable False when the phone has no location access. The path is then empty
 *   and cells show at their saved positions.
 * @property withoutPosition The number of incidents that have no position. The list still holds them
 *   in the Timeline.
 * @property partial True when a layer could not be read. The other layers still show.
 * @property history Cells that the phone saw before the range and not in it. Read only when the
 *   history layer is on.
 */
@Immutable
data class MapData(
    val cells: List<MapCell>,
    val incidents: List<MapIncident>,
    val places: List<MapPlace>,
    val path: List<PathPoint>,
    val pathThinned: Boolean,
    val hexes: List<HexCell>,
    val hexesThinned: Boolean,
    val locationAvailable: Boolean,
    val withoutPosition: Int,
    val partial: Boolean,
    val history: List<MapCell> = emptyList(),
) {
    /** The number of cells with the untrusted mark or verdict. */
    val untrustedCells: Int
        get() = cells.count { it.state == TowerState.UNTRUSTED }

    /** True when nothing shows: no cell, path, hex, incident or place. */
    val isEmpty: Boolean
        get() = cells.isEmpty() && path.isEmpty() && hexes.isEmpty() && incidents.isEmpty() && places.isEmpty()
}

/** What the map has to show. */
sealed interface MapContent {
    /** The first read is not done. */
    data object Loading : MapContent

    /** No cell reader on this build, or the reader failed. */
    data object Unavailable : MapContent

    /** The data of the range. */
    data class Ready(val data: MapData) : MapContent
}

/** What happened to the last save of a place. */
enum class PlaceSaveState {
    /** Nothing to report. */
    IDLE,

    /** The place is saving. */
    SAVING,

    /** The store has no room for another place. */
    FULL,

    /** The store could not save the place. */
    FAILED,
}

/**
 * The form of the sheet that adds a place.
 *
 * @property at The point that the user pressed.
 */
@Immutable
data class AddPlaceDraft(
    val at: MapPosition,
    val name: String = "",
    val level: Level = Level.GUARD,
    val radiusM: Int = DEFAULT_RADIUS_M,
    val save: PlaceSaveState = PlaceSaveState.IDLE,
) {
    /** True when the name is not blank, so the place can save. */
    val canSave: Boolean
        get() = name.isNotBlank() && save != PlaceSaveState.SAVING

    companion object {
        /** The radius that the form starts with, in metres. */
        const val DEFAULT_RADIUS_M: Int = 500

        /** The radius choices, in metres. */
        val RADIUS_CHOICES_M: List<Int> = listOf(250, 500, 1_000, 5_000)
    }
}

/**
 * A request to move the camera. [token] changes for each request, so the same target can come twice.
 */
@Immutable
data class MapFocus(val position: MapPosition, val token: Long)

/**
 * The state of the map screen.
 *
 * @property sim The SIM that the map shows, or null for all SIMs.
 * @property check The check family that limits the incidents, or null for all incidents.
 * @property sheet The height of the sheet.
 * @property addPlace The form of the add-place sheet, or null when it is closed.
 * @property focus The last camera request from the route or the list, or null.
 * @property dataStatus The state of the map data (tiles), or null when this build has no status feed.
 * @property cellDetail The history of the selected cell for the selection card, or null while it
 *   loads, when no cell is selected, or when it cannot be read.
 * @property pickingPlace True while the map waits for a long press that picks a place. It ends when the
 *   add-place sheet opens or the route changes.
 */
@Immutable
data class MapUiState(
    val range: MapRange = MapRange.WEEK,
    val sim: SimSlot? = null,
    val check: CheckKind? = null,
    val layers: MapLayers = MapLayers(),
    val tab: MapListTab = MapListTab.CELLS,
    val sheet: MapSheetHeight = MapSheetHeight.Peek,
    val panel: MapPanel = MapPanel.NONE,
    val selection: MapSelection = MapSelection.None,
    val addPlace: AddPlaceDraft? = null,
    val focus: MapFocus? = null,
    val content: MapContent = MapContent.Loading,
    val dataStatus: MapDataStatus? = null,
    val cellDetail: MapCellDetail? = null,
    val pickingPlace: Boolean = false,
)
