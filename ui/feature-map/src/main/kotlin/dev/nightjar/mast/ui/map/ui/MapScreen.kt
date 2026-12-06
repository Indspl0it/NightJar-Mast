package dev.nightjar.mast.ui.map.ui

import android.Manifest
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.ui.design.chart.core.rememberIncidentMarkColors
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import dev.nightjar.mast.ui.design.component.map.MapSheetScaffold
import dev.nightjar.mast.ui.design.component.map.MapToolbar
import dev.nightjar.mast.ui.design.component.map.MapToolbarItem
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.R
import dev.nightjar.mast.ui.map.basemap.BaseMapViewModel
import dev.nightjar.mast.ui.map.basemap.EmptyAreaReason
import dev.nightjar.mast.ui.map.basemap.MapTilesViewModel
import dev.nightjar.mast.ui.map.location.CameraMode
import dev.nightjar.mast.ui.map.location.LocationUiState
import dev.nightjar.mast.ui.map.location.LocationViewModel
import dev.nightjar.mast.ui.map.location.locationQuestionBlocked
import dev.nightjar.mast.ui.map.location.openAppDetailsSettings
import dev.nightjar.mast.ui.map.vm.MapContent
import dev.nightjar.mast.ui.map.vm.MapData
import dev.nightjar.mast.ui.map.vm.MapLayers
import dev.nightjar.mast.ui.map.vm.MapListTab
import dev.nightjar.mast.ui.map.vm.MapPanel
import dev.nightjar.mast.ui.map.vm.MapRange
import dev.nightjar.mast.ui.map.vm.MapUiState
import dev.nightjar.mast.ui.map.vm.MapViewModel
import kotlin.math.max

/** What the user does on the map screen. The route builds it from the view models. */
internal class MapScreenActions(
    val onRange: (MapRange) -> Unit,
    val onTab: (MapListTab) -> Unit,
    val onSheet: (MapSheetHeight) -> Unit,
    val onPinCell: (String) -> Unit,
    val onListCell: (String) -> Unit,
    val onPinIncident: (Long) -> Unit,
    val onListIncident: (Long) -> Unit,
    val onPinPlace: (String) -> Unit,
    val onListPlace: (String) -> Unit,
    val onHex: (Long) -> Unit,
    val onClearSelection: () -> Unit,
    val onClearCheck: () -> Unit,
    val onOpenCell: (String) -> Unit,
    val onOpenIncident: (Long) -> Unit,
    val onOpenLayers: () -> Unit,
    val onLayers: ((MapLayers) -> MapLayers) -> Unit,
    val onClosePanel: () -> Unit,
    val onAddPlace: (MapPosition) -> Unit,
    val onPlaceName: (String) -> Unit,
    val onPlaceLevel: (Level) -> Unit,
    val onPlaceRadius: (Int) -> Unit,
    val onSavePlace: () -> Unit,
    val onAllowLocation: () -> Unit,
    val onLocate: () -> Unit,
    val onPan: () -> Unit,
    val onSettled: () -> Unit,
)

private val SCALE_HEIGHT = 20.dp
private val EDGE = 12.dp
private val ZOOM_GAP = 8.dp
private val PEEK = 110.dp
private const val HALF = 0.5f
private const val SCALE_MAX_DP = 96f
private const val BYTES_UNKNOWN = 0L

/** The map tab, wired to its view models. */
@Composable
fun MapRoute(route: Route.Map, navigator: FeatureNavigator) {
    val map: MapViewModel = hiltViewModel()
    val location: LocationViewModel = hiltViewModel()
    val base: BaseMapViewModel = hiltViewModel()
    val tiles: MapTilesViewModel = hiltViewModel()
    LaunchedEffect(route) { map.onRoute(route) }
    val state by map.uiState.collectAsStateWithLifecycle()
    val locationState by location.uiState.collectAsStateWithLifecycle()
    val baseMapState by base.uiState.collectAsStateWithLifecycle()
    val tilesState by tiles.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // The user can allow location in the Android settings and come back: read it again each time.
    LifecycleResumeEffect(location) {
        location.refreshPermission()
        onPauseOrDispose { }
    }
    // After a second refusal Android answers a request at once with no dialog. Then the request
    // opens the settings of the app, so it always does something.
    var blocked by rememberSaveable { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        location.refreshPermission()
        blocked = result.values.none { it } && locationQuestionBlocked(context)
    }
    val askLocation: () -> Unit = {
        if (blocked) {
            openAppDetailsSettings(context)
        } else {
            permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
    }
    val fix = when (val l = locationState) {
        is LocationUiState.Fixed -> l.fix
        else -> null
    }
    val following = (locationState as? LocationUiState.Fixed)?.mode?.let { it != CameraMode.FREE } == true
    val user = fix?.let { MapUser(MapPosition(it.latitude, it.longitude), it.accuracyMetres) }
    // The camera lives in a holder. Only the map stage reads it, so a pan or pinch frame draws the
    // map stage and not this route, the toolbar or the sheet.
    val cameraState = rememberSaveable(saver = MapCameraState.Saver) { MapCameraState() }
    val cameraOf = remember(cameraState) { { cameraState.camera } }
    val onCamera = remember(cameraState) { { camera: ViewCamera -> cameraState.set(camera) } }
    // Counts the finished moves of the camera. The map surface plans the area on screen once for each.
    var settleTick by remember { mutableIntStateOf(0) }
    var covered by remember { mutableStateOf(true) }
    var emptyReason by remember { mutableStateOf(EmptyAreaReason.NOT_DOWNLOADED) }
    // The map input plans the circle around a new position. A position change asks only when it
    // enters a new 1/16 degree cell, and a failed ask waits for the next new place.
    LaunchedEffect(fix?.latitude, fix?.longitude) {
        if (fix != null) tiles.onPosition(fix.latitude, fix.longitude, fix.accuracyMetres)
    }
    // One actions object for the life of the screen. A new object on each draw would redraw the whole
    // sheet on each camera frame.
    val latestAskLocation by rememberUpdatedState(askLocation)
    val latestLocationState by rememberUpdatedState(locationState)
    val actions = remember(map, location, navigator) {
        MapScreenActions(
            onRange = map::selectRange,
            onTab = map::selectTab,
            onSheet = map::setSheet,
            onPinCell = { map.selectCell(it, focus = false) },
            onListCell = { map.selectCell(it, focus = true) },
            onPinIncident = { map.selectIncident(it, focus = false) },
            onListIncident = { map.selectIncident(it, focus = true) },
            onPinPlace = { map.selectPlace(it, focus = false) },
            onListPlace = { map.selectPlace(it, focus = true) },
            onHex = map::selectHex,
            onClearSelection = map::clearSelection,
            onClearCheck = map::clearCheckFilter,
            onOpenCell = { navigator.navigate(Route.Cell(it)) },
            onOpenIncident = { navigator.navigate(Route.Incident(it)) },
            onOpenLayers = map::openLayers,
            onLayers = map::updateLayers,
            onClosePanel = map::closePanel,
            onAddPlace = map::startAddPlace,
            onPlaceName = map::setPlaceName,
            onPlaceLevel = map::setPlaceLevel,
            onPlaceRadius = map::setPlaceRadius,
            onSavePlace = map::savePlace,
            onAllowLocation = { latestAskLocation() },
            onLocate = {
                if (latestLocationState is LocationUiState.NoPermission) latestAskLocation() else location.onCentreTap()
            },
            onPan = location::onUserPan,
            onSettled = { settleTick++ },
        )
    }
    MapScreen(
        state = state,
        user = user,
        following = following,
        camera = cameraOf,
        onCamera = onCamera,
        actions = actions,
        mapNote = if (covered) null else stringResource(emptyAreaText(emptyReason)),
        mapSurface = { view, size ->
            BaseMapSurface(
                camera = view,
                size = size,
                layers = baseMapState,
                tiles = tilesState,
                settleTick = settleTick,
                onAreaShown = base::onAreaShown,
                onCameraSettled = tiles::onCameraSettled,
                onCoverage = { has, reason ->
                    covered = has
                    emptyReason = reason
                },
            )
        },
    )
}

/**
 * The map screen: the map fills the screen, the toolbar floats on it, and the sheet at the bottom
 * has three heights. The map surface is a slot, so a screenshot test can put a flat stand-in there:
 * the native tiles do not draw in a JVM render.
 *
 * @param camera Gives the view, or null until the first fit. It is a function, and only the map stage
 *   calls it, so a camera frame does not draw the sheet. The screen asks for the first view through
 *   [onCamera] when it has data or a fix.
 * @param following True while the camera follows the phone.
 * @param mapNote A line about the map tiles from the base map, used when the map data feed says nothing.
 */
@Composable
internal fun MapScreen(
    state: MapUiState,
    user: MapUser?,
    following: Boolean,
    camera: () -> ViewCamera?,
    onCamera: (ViewCamera) -> Unit,
    actions: MapScreenActions,
    modifier: Modifier = Modifier,
    mapNote: String? = null,
    mapSurface: @Composable (ViewCamera, DpSize) -> Unit = { _, _ -> },
) {
    // One mark colour for the whole screen: the map, the lists, the cards and the legend share it.
    val levels = (state.content as? MapContent.Ready)?.data?.incidents.orEmpty().map { it.verdict.markLevel() }
    val mark = rememberIncidentMarkColors(levels).mark
    CompositionLocalProvider(LocalMapMark provides mark) {
        MapScreenLayout(state, user, following, camera, onCamera, actions, modifier, mapNote, mapSurface)
    }
}

@Composable
private fun MapScreenLayout(
    state: MapUiState,
    user: MapUser?,
    following: Boolean,
    camera: () -> ViewCamera?,
    onCamera: (ViewCamera) -> Unit,
    actions: MapScreenActions,
    modifier: Modifier,
    mapNote: String?,
    mapSurface: @Composable (ViewCamera, DpSize) -> Unit,
) {
    val dataLine = dataLine(state.dataStatus) ?: mapNote
    val sheetActions = remember(actions) {
        MapSheetActions(
            onRange = actions.onRange,
            onTab = actions.onTab,
            onCell = actions.onListCell,
            onIncident = actions.onListIncident,
            onPlace = actions.onListPlace,
            onCloseSelection = actions.onClearSelection,
            onOpenCell = actions.onOpenCell,
            onOpenIncident = actions.onOpenIncident,
            onClearCheck = actions.onClearCheck,
            onAllowLocation = actions.onAllowLocation,
        )
    }
    Box(modifier.fillMaxSize()) {
        MapSheetScaffold(
            height = state.sheet,
            onHeightChange = actions.onSheet,
            map = { MapStage(state, user, following, camera, onCamera, actions, mapSurface) },
            sheet = {
                MapSheetBody(
                    state = state,
                    dataLine = dataLine,
                    expanded = state.sheet != MapSheetHeight.Peek,
                    actions = sheetActions,
                    user = user?.position,
                )
            },
        )
        when (state.panel) {
            MapPanel.NONE -> Unit
            MapPanel.LAYERS -> LayersSheet(state.layers, actions.onLayers, actions.onClosePanel)
            MapPanel.ADD_PLACE -> state.addPlace?.let { draft ->
                AddPlaceSheet(
                    draft = draft,
                    actions = AddPlaceActions(
                        onName = actions.onPlaceName,
                        onLevel = actions.onPlaceLevel,
                        onRadius = actions.onPlaceRadius,
                        onSave = actions.onSavePlace,
                        onDismiss = actions.onClosePanel,
                    ),
                )
            }
        }
    }
}

/** The region above the sheet height that the sheet covers, in dp. */
private fun sheetInset(height: MapSheetHeight, available: Float): Float = when (height) {
    MapSheetHeight.Peek -> PEEK.value.coerceAtMost(available)
    MapSheetHeight.Half, MapSheetHeight.Full -> max(available * HALF, PEEK.value.coerceAtMost(available))
}

@Composable
private fun MapStage(
    state: MapUiState,
    user: MapUser?,
    following: Boolean,
    cameraOf: () -> ViewCamera?,
    onCamera: (ViewCamera) -> Unit,
    actions: MapScreenActions,
    mapSurface: @Composable (ViewCamera, DpSize) -> Unit,
) {
    val colors = NjMastTheme.colors
    val data = (state.content as? MapContent.Ready)?.data
    BoxWithConstraints(Modifier.fillMaxSize().background(colors.surface2)) {
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        val inset = sheetInset(state.sheet, heightDp)
        // The only read of the camera on the screen: a camera frame draws this block and nothing above it.
        val camera = cameraOf()
        val latestCamera by rememberUpdatedState(camera)
        val latestOnCamera by rememberUpdatedState(onCamera)
        val fitPoints by remember(data, user) { derivedStateOf { fitPoints(data, user) } }

        // The first view: all the cells, the path and the places, or the phone when there is no data.
        LaunchedEffect(camera == null, fitPoints, widthDp, heightDp) {
            if (camera == null) {
                fitCamera(fitPoints, widthDp, heightDp, inset)?.let(onCamera)
            }
        }
        // A request from the route or from a list row: move there and stay at least at the focus zoom.
        var handledFocus by rememberSaveable { mutableLongStateOf(-1L) }
        val focus = state.focus
        LaunchedEffect(focus?.token) {
            if (focus != null && focus.token != handledFocus) {
                handledFocus = focus.token
                val zoom = max(latestCamera?.zoom ?: MapZoom.DEFAULT, MapZoom.FOCUS)
                latestOnCamera(ViewCamera(focus.position.lat, focus.position.lon, zoom))
            }
        }
        // The camera follows the phone while the user has not moved the map.
        LaunchedEffect(user?.position, following) {
            if (following && user != null) {
                latestOnCamera(ViewCamera(user.position.lat, user.position.lon, latestCamera?.zoom ?: MapZoom.FOCUS))
            }
        }
        var pinch by remember { mutableFloatStateOf(1f) }
        // A step of the zoom buttons moves the camera like a finished pinch: the user left the phone, and
        // the tile plan runs for the new level.
        val zoomBy: (Int) -> Unit = { step ->
            val now = latestCamera
            if (now != null) {
                val zoom = MapZoom.clamp(now.zoom + step)
                if (zoom != now.zoom) {
                    pinch = 1f
                    latestOnCamera(now.copy(zoom = zoom))
                    actions.onPan()
                    actions.onSettled()
                }
            }
        }
        val view = camera?.let { MapViewport(it, widthDp, heightDp, inset) }
        if (camera != null && view != null) {
            mapSurface(camera, DpSize(maxWidth, maxHeight))
            if (data != null) {
                MapOverlay(
                    data = data,
                    layers = state.layers,
                    showHexes = state.range.showsHexes,
                    selection = state.selection,
                    viewport = view,
                    user = user,
                    actions = MapOverlayActions(
                        onCell = actions.onPinCell,
                        onCluster = { group ->
                            val at = view.position(group.at.x, group.at.y)
                            onCamera(ViewCamera(at.lat, at.lon, (camera.zoom + 2).coerceAtMost(MapZoom.MAX)))
                        },
                        onIncident = actions.onPinIncident,
                        onPlace = actions.onPinPlace,
                        onHex = actions.onHex,
                        onBackground = actions.onClearSelection,
                        onLongPress = actions.onAddPlace,
                        onTransform = { dx, dy, factor ->
                            val now = latestCamera ?: camera
                            val moved = MapViewport(now, widthDp, heightDp, inset).panned(dx, dy)
                            val (zoom, rest) = zoomAfterPinch(now.zoom, pinch, factor)
                            pinch = rest
                            latestOnCamera(moved.copy(zoom = zoom))
                            if (dx != 0f || dy != 0f) actions.onPan()
                        },
                        onSettled = {
                            pinch = 1f
                            actions.onSettled()
                        },
                    ),
                )
            }
            ScaleBar(view, Modifier.align(Alignment.BottomStart).padding(start = EDGE, bottom = inset.dp + EDGE))
        }
        Column(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(EDGE)) {
            MapToolbar(
                listOf(
                    MapToolbarItem("layers", stringResource(R.string.mapscreen_action_layers), actions.onOpenLayers),
                    MapToolbarItem("my_location", stringResource(R.string.mapscreen_action_locate), actions.onLocate, selected = following),
                ),
            )
            Spacer(Modifier.height(ZOOM_GAP))
            // Zoom in and zoom out sit together as one pair. A button at the end of the zoom range is off.
            MapToolbar(
                listOf(
                    MapToolbarItem(
                        icon = "add",
                        contentDescription = stringResource(R.string.mapscreen_action_zoom_in),
                        onClick = { zoomBy(1) },
                        enabled = (camera?.zoom ?: MapZoom.DEFAULT) < MapZoom.MAX,
                    ),
                    MapToolbarItem(
                        icon = "remove",
                        contentDescription = stringResource(R.string.mapscreen_action_zoom_out),
                        onClick = { zoomBy(-1) },
                        enabled = (camera?.zoom ?: MapZoom.DEFAULT) > MapZoom.MIN,
                    ),
                ),
            )
            Spacer(Modifier.height(ZOOM_GAP))
            // Add place is its own group under the zoom pair.
            MapToolbar(
                listOf(
                    MapToolbarItem(
                        icon = "location_on",
                        contentDescription = stringResource(R.string.mapscreen_action_add_place),
                        onClick = { (latestCamera ?: camera)?.let { actions.onAddPlace(it.centre) } },
                    ),
                ),
            )
        }
        if (state.range.showsHexes && state.layers.path) {
            Row(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(EDGE)) {
                Text(
                    stringResource(R.string.mapscreen_hex_legend),
                    style = NjMastTheme.type.sub,
                    color = colors.text1,
                    modifier = Modifier
                        .background(colors.surface1, NjMastTheme.shapes.pill)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** The points that the first view must show: the cells, the places, the incidents, the path ends, the phone. */
internal fun fitPoints(data: MapData?, user: MapUser?): List<MapPosition> {
    val points = ArrayList<MapPosition>()
    data?.let {
        it.cells.forEach { cell -> cell.position?.let(points::add) }
        it.places.forEach { place -> points.add(place.position) }
        it.incidents.forEach { incident -> points.add(incident.position) }
        it.hexes.forEach { hex -> points.addAll(hex.corners) }
        if (it.path.isNotEmpty()) {
            points.add(MapPosition(it.path.minOf { p -> p.lat }, it.path.minOf { p -> p.lon }))
            points.add(MapPosition(it.path.maxOf { p -> p.lat }, it.path.maxOf { p -> p.lon }))
        }
    }
    if (points.isEmpty()) user?.let { points.add(it.position) }
    return points
}

@Composable
private fun ScaleBar(view: MapViewport, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val (metres, lengthDp) = scaleBar(view, SCALE_MAX_DP)
    val text = if (metres >= KILOMETRE) {
        stringResource(R.string.mapscreen_scale_km, metres / KILOMETRE)
    } else {
        stringResource(R.string.mapscreen_scale_m, metres)
    }
    Column(modifier) {
        Text(text, style = NjMastTheme.type.sub, color = colors.text1)
        Canvas(Modifier.size(width = lengthDp.dp, height = SCALE_HEIGHT / 2)) {
            val stroke = 2.dp.toPx()
            drawLine(colors.text1, Offset(0f, size.height - stroke), Offset(size.width, size.height - stroke), stroke)
            drawLine(colors.text1, Offset(0f, size.height * 0.4f), Offset(0f, size.height), stroke)
            drawLine(colors.text1, Offset(size.width, size.height * 0.4f), Offset(size.width, size.height), stroke)
        }
    }
}

private const val KILOMETRE = 1_000

/** The map data line under the range choice, or null when the map data is ready or not reported. */
@Composable
private fun dataLine(status: MapDataStatus?): String? = when (status) {
    null, MapDataStatus.Ready -> null
    is MapDataStatus.NotDownloaded -> stringResource(
        if (status.online) R.string.mapscreen_data_not_downloaded_online else R.string.mapscreen_data_not_downloaded_offline,
    )
    is MapDataStatus.Downloading ->
        if (status.region.isBlank()) {
            stringResource(R.string.mapscreen_data_downloading_plain)
        } else {
            stringResource(R.string.mapscreen_data_downloading, status.region, status.percent)
        }
    is MapDataStatus.NeedsStorage -> stringResource(
        R.string.mapscreen_data_needs_storage,
        Formatter.formatShortFileSize(LocalContext.current, status.bytes.coerceAtLeast(BYTES_UNKNOWN)),
    )
    MapDataStatus.Unavailable -> stringResource(R.string.mapscreen_data_unavailable)
}
