package dev.nightjar.mast.ui.map.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.HexCell
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PathPoint
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.ui.design.chart.core.ChartMarkLevel
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.component.protect.CellPin
import dev.nightjar.mast.ui.design.component.protect.CellPinShape
import dev.nightjar.mast.ui.design.component.protect.ClusterPin
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.map.vm.MapCell
import dev.nightjar.mast.ui.map.vm.MapData
import dev.nightjar.mast.ui.map.vm.MapLayers
import dev.nightjar.mast.ui.map.vm.MapPlace
import dev.nightjar.mast.ui.map.vm.MapSelection

/** The phone on the map. [accuracyM] is the radius of the fix, or null when not reported. */
@Immutable
internal data class MapUser(val position: MapPosition, val accuracyM: Double?)

/** What the user does on the map. */
internal class MapOverlayActions(
    val onCell: (String) -> Unit,
    val onCluster: (PinGroup) -> Unit,
    val onIncident: (Long) -> Unit,
    val onPlace: (String) -> Unit,
    val onHex: (Long) -> Unit,
    val onBackground: () -> Unit,
    val onLongPress: (MapPosition) -> Unit,
    /** The map moved by this many dp under the finger, and the pinch factor. */
    val onTransform: (dxDp: Float, dyDp: Float, zoomFactor: Float) -> Unit,
    /** A gesture of the finger ended after it moved the map. */
    val onSettled: () -> Unit,
)

/** A path run: consecutive points of one network type and one cipher state. */
internal class PathRun(val net: ChartNetworkType?, val encrypted: Boolean?, val points: List<Offset>)

/** The largest time between two path points that the line still joins (15 minutes). */
private const val PATH_GAP_MS = 15L * 60_000L

/**
 * Splits [path] into runs for drawing. A run ends where the network type or the cipher state
 * changes, and a gap of more than 15 minutes between two points breaks the line. A new run after a
 * change starts at the last point of the earlier run, so the line stays whole.
 */
internal fun pathRuns(path: List<PathPoint>, project: (PathPoint) -> Offset): List<PathRun> {
    if (path.isEmpty()) return emptyList()
    val runs = ArrayList<PathRun>()
    var points = ArrayList<Offset>()
    var net: ChartNetworkType? = path.first().netType.toChart()
    var encrypted: Boolean? = path.first().encrypted
    var previous: PathPoint? = null
    for (point in path) {
        val here = project(point)
        val before = previous
        val pointNet = point.netType.toChart()
        val gap = before != null && point.atMs - before.atMs > PATH_GAP_MS
        val changed = before != null && (pointNet != net || point.encrypted != encrypted)
        if (before != null && (gap || changed)) {
            if (points.size > 1) runs.add(PathRun(net, encrypted, points))
            points = ArrayList()
            if (!gap) points.add(project(before))
            net = pointNet
            encrypted = point.encrypted
        }
        points.add(here)
        previous = point
    }
    if (points.size > 1) runs.add(PathRun(net, encrypted, points))
    return runs
}

/** The network type with the most time in [cell], all SIMs counted, or null for an empty cell. */
internal fun dominantNet(cell: HexCell): ChartNetworkType? {
    val byType = LinkedHashMap<ChartNetworkType, Long>()
    for (time in cell.timeByNetType) {
        val type = time.netType.toChart() ?: continue
        byType[type] = (byType[type] ?: 0L) + time.durationMs
    }
    return byType.maxByOrNull { it.value }?.key
}

/**
 * The pin shape of a cell. Only an untrusted cell is the mark diamond. A suspect cell is the rounded
 * square of a cell tied to an alert. A cell without a state is the known shape.
 */
internal fun MapCell.pinShape(): CellPinShape = when (state) {
    TowerState.UNTRUSTED -> CellPinShape.Untrusted
    TowerState.SUSPECT -> CellPinShape.Incident
    TowerState.NEW -> CellPinShape.New
    TowerState.KNOWN, null -> CellPinShape.Known
}

private val PIN_HIT = 48.dp
private val CLUSTER_SIZE = 40.dp
private val INCIDENT_SIZE = 40.dp
private val INCIDENT_MARK = 18.dp

/**
 * The layers over the map surface: hex cells, place outlines, the path, the phone, the pins, the
 * clusters and the incident marks. It also handles the touch: one finger moves the map, two fingers
 * zoom, a tap on empty map clears the selection, and a long press asks to add a place.
 *
 * It draws on a transparent surface, so the base map shows under it. Without a base map the map
 * shows only these layers.
 */
@Composable
internal fun MapOverlay(
    data: MapData,
    layers: MapLayers,
    showHexes: Boolean,
    selection: MapSelection,
    viewport: MapViewport,
    user: MapUser?,
    actions: MapOverlayActions,
    modifier: Modifier = Modifier,
) {
    val colors = NjMastTheme.colors
    val density = LocalDensity.current.density
    val latestViewport by rememberUpdatedState(viewport)
    val latestActions by rememberUpdatedState(actions)
    val latestData by rememberUpdatedState(data)
    val latestShowHexes by rememberUpdatedState(showHexes)
    val showIncidents = layers.incidents
    val incidents = if (showIncidents) data.incidents.filter { viewport.contains(viewport.offset(it.position), 24f) } else emptyList()
    val mark = LocalMapMark.current
    val hexRuns = if (showHexes) remember(data.hexes) { data.hexes.map { it to dominantNet(it) } } else emptyList()
    val groups = if (layers.cells) groupPins(data.cells, viewport) else emptyList()
    val places = if (layers.places) data.places else emptyList()

    Box(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { at ->
                        val view = latestViewport
                        val hit = if (latestShowHexes) {
                            hexAt(latestData.hexes, view, at.x / density, at.y / density)
                        } else {
                            null
                        }
                        if (hit != null) latestActions.onHex(hit.gridIndex) else latestActions.onBackground()
                    },
                    onLongPress = { at ->
                        val view = latestViewport
                        latestActions.onLongPress(view.position(at.x / density, at.y / density))
                    },
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val slop = viewConfiguration.touchSlop
                    var moved = false
                    var travelled = 0f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pan = event.calculatePan()
                        val zoom = event.calculateZoom()
                        if (!moved) {
                            travelled += pan.getDistance()
                            moved = travelled >= slop || abs(zoom - 1f) > PINCH_SLOP
                        }
                        if (moved && (pan != Offset.Zero || zoom != 1f)) {
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                            latestActions.onTransform(pan.x / density, pan.y / density, zoom)
                        }
                    } while (event.changes.any { it.pressed })
                    if (moved) latestActions.onSettled()
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val d = this.density
            fun px(position: MapPosition): Offset = viewport.offset(position).let { Offset(it.x * d, it.y * d) }

            if (layers.history) {
                val ring = Stroke(width = 1.4f * d)
                data.history.forEach { cell ->
                    val position = cell.position ?: return@forEach
                    val at = px(position)
                    drawCircle(colors.text2, radius = 5f * d, center = at, style = ring)
                }
            }
            // One path for all hexes, reused: a new path for each hex on each frame floods the allocator.
            val shape = Path()
            hexRuns.forEach { (hex, net) ->
                val tint = net?.let { colors.networkRampColor(it) } ?: colors.chartNeutral
                shape.rewind()
                hex.corners.forEachIndexed { i, corner ->
                    val at = px(corner)
                    if (i == 0) shape.moveTo(at.x, at.y) else shape.lineTo(at.x, at.y)
                }
                shape.close()
                drawPath(shape, tint.copy(alpha = HEX_FILL_ALPHA), style = Fill)
                drawPath(shape, tint, style = Stroke(width = 1f * d))
            }
            places.forEach { place ->
                val at = px(place.position)
                val dash = Stroke(width = 1.5f * d, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * d, 5f * d)))
                if (place.outline.size >= 3) {
                    // A city boundary: the outline itself, not the circle of the same area.
                    shape.rewind()
                    place.outline.forEachIndexed { i, corner ->
                        val p = px(corner)
                        if (i == 0) shape.moveTo(p.x, p.y) else shape.lineTo(p.x, p.y)
                    }
                    shape.close()
                    drawPath(shape, colors.text2.copy(alpha = PLACE_FILL_ALPHA), style = Fill)
                    drawPath(shape, colors.text1, style = dash)
                } else {
                    val radius = viewport.metresToDp(place.radiusM.toDouble()) * d
                    drawCircle(colors.text2.copy(alpha = PLACE_FILL_ALPHA), radius = radius, center = at, style = Fill)
                    drawCircle(colors.text1, radius = radius, center = at, style = dash)
                }
            }
            if (layers.path && !showHexes) drawPhonePath(data.path, viewport, d, colors.networkRampColors(), colors.text2, colors.surface1)
            user?.let { drawUser(viewport, it, d, colors.primary, colors.surface1) }
            drawSelection(selection, data, viewport, d, colors.primary)
        }
        groups.forEach { group ->
            if (group.isCluster) {
                Box(Modifier.offset(group.at.x.dp - CLUSTER_SIZE / 2, group.at.y.dp - CLUSTER_SIZE / 2)) {
                    ClusterPin(
                        count = group.cells.size,
                        hasUntrusted = group.cells.any { it.state == TowerState.UNTRUSTED },
                        onClick = { latestActions.onCluster(group) },
                    )
                }
            } else {
                val cell = group.cells.first()
                Box(Modifier.offset(group.at.x.dp - PIN_HIT / 2, group.at.y.dp - PIN_HIT / 2)) {
                    CellPin(shape = cell.pinShape(), onClick = { latestActions.onCell(cell.cellKey) })
                }
            }
        }
        places.forEach { place -> PlacePin(place, viewport) { latestActions.onPlace(place.id) } }
        incidents.forEach { incident ->
            val at = viewport.offset(incident.position)
            Box(Modifier.offset(at.x.dp - INCIDENT_SIZE / 2, at.y.dp - INCIDENT_SIZE / 2)) {
                IncidentMark(
                    verdict = incident.verdict,
                    description = incidentMarkDescription(incident),
                    mark = mark,
                    onClick = { latestActions.onIncident(incident.id) },
                )
            }
        }
    }
}

private const val HEX_FILL_ALPHA = 0.30f
private const val PINCH_SLOP = 0.02f
private const val PLACE_FILL_ALPHA = 0.08f

/** The hex cell that holds the dp point ([xDp], [yDp]), or null. A point-in-polygon test on screen. */
internal fun hexAt(hexes: List<HexCell>, viewport: MapViewport, xDp: Float, yDp: Float): HexCell? =
    hexes.firstOrNull { hex ->
        val corners = hex.corners.map { viewport.offset(it) }
        insidePolygon(corners, xDp, yDp)
    }

/** The even-odd rule: true when ([x], [y]) is inside the polygon of [corners]. */
internal fun insidePolygon(corners: List<Offset>, x: Float, y: Float): Boolean {
    var inside = false
    var j = corners.lastIndex
    for (i in corners.indices) {
        val a = corners[i]
        val b = corners[j]
        if ((a.y > y) != (b.y > y) && x < (b.x - a.x) * (y - a.y) / (b.y - a.y) + a.x) inside = !inside
        j = i
    }
    return inside
}

/**
 * The one mark colour of the screen. The map screen resolves it once from all incidents, so the
 * colour budget counts one chart that carries marks. The default is unspecified.
 */
internal val LocalMapMark = staticCompositionLocalOf { Color.Unspecified }

/** The chart mark level of a verdict. An information incident has no mark level. */
internal fun Verdict.markLevel(): ChartMarkLevel? = when (this) {
    Verdict.LIKELY_ATTACK -> ChartMarkLevel.Bad
    Verdict.WORTH_A_LOOK -> ChartMarkLevel.Warn
    Verdict.INFO -> null
}

private fun NjColors.networkRampColors(): Map<ChartNetworkType, Color> =
    ChartNetworkType.entries.associateWith { networkRampColor(it) }

private fun DrawScope.drawPhonePath(
    path: List<PathPoint>,
    viewport: MapViewport,
    d: Float,
    ramp: Map<ChartNetworkType, Color>,
    neutral: Color,
    halo: Color,
) {
    val runs = pathRuns(path) { point -> viewport.offset(MapPosition(point.lat, point.lon)).let { Offset(it.x * d, it.y * d) } }
    runs.forEach { run ->
        val line = Path().apply {
            run.points.forEachIndexed { i, at -> if (i == 0) moveTo(at.x, at.y) else lineTo(at.x, at.y) }
        }
        val color = run.net?.let { ramp[it] } ?: neutral
        val effect = when (run.encrypted) {
            false -> PathEffect.dashPathEffect(floatArrayOf(9f * d, 7f * d))
            null -> PathEffect.dashPathEffect(floatArrayOf(1f * d, 7f * d))
            true -> null
        }
        // A halo under the line keeps it readable over a busy base map.
        drawPath(line, halo, style = Stroke(width = 7f * d, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(
            line,
            color,
            style = Stroke(
                width = 4f * d,
                cap = if (run.encrypted == null) StrokeCap.Round else StrokeCap.Butt,
                join = StrokeJoin.Round,
                pathEffect = effect,
            ),
        )
    }
}

private fun DrawScope.drawUser(viewport: MapViewport, user: MapUser, d: Float, color: Color, halo: Color) {
    val at = viewport.offset(user.position).let { Offset(it.x * d, it.y * d) }
    val accuracy = user.accuracyM?.let { viewport.metresToDp(it) * d }
    if (accuracy != null && accuracy > 8f * d) {
        drawCircle(color.copy(alpha = 0.14f), radius = accuracy, center = at, style = Fill)
    }
    drawCircle(halo, radius = 9f * d, center = at)
    drawCircle(color, radius = 6f * d, center = at)
}

private fun DrawScope.drawSelection(
    selection: MapSelection,
    data: MapData,
    viewport: MapViewport,
    d: Float,
    color: Color,
) {
    fun at(position: MapPosition): Offset = viewport.offset(position).let { Offset(it.x * d, it.y * d) }
    when (selection) {
        MapSelection.None -> Unit
        is MapSelection.Cell -> data.cells.firstOrNull { it.cellKey == selection.cellKey }?.let { cell ->
            val position = cell.position ?: return@let
            drawCircle(color, radius = 17f * d, center = at(position), style = Stroke(width = 2.5f * d))
            // An estimate shows where the cell can be: a dashed ring, never a sharp point.
            val uncertainty = cell.uncertaintyM
            if (cell.positionIsEstimate && uncertainty != null && uncertainty > 0) {
                val radius = viewport.metresToDp(uncertainty.toDouble()) * d
                drawCircle(color.copy(alpha = 0.10f), radius = radius, center = at(position), style = Fill)
                drawCircle(
                    color,
                    radius = radius,
                    center = at(position),
                    style = Stroke(width = 1.5f * d, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f * d, 5f * d))),
                )
            }
        }
        is MapSelection.Incident -> data.incidents.firstOrNull { it.id == selection.id }?.position?.let {
            drawCircle(color, radius = 17f * d, center = at(it), style = Stroke(width = 2.5f * d))
        }
        is MapSelection.Place -> data.places.firstOrNull { it.id == selection.id }?.let { place ->
            if (place.outline.size >= 3) {
                val outline = Path().apply {
                    place.outline.forEachIndexed { i, corner ->
                        val p = at(corner)
                        if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                    }
                    close()
                }
                drawPath(outline, color, style = Stroke(width = 2.5f * d, join = StrokeJoin.Round))
            } else {
                drawCircle(
                    color,
                    radius = viewport.metresToDp(place.radiusM.toDouble()) * d,
                    center = at(place.position),
                    style = Stroke(width = 2.5f * d),
                )
            }
        }
        is MapSelection.Hex -> data.hexes.firstOrNull { it.gridIndex == selection.gridIndex }?.let { hex ->
            val outline = Path().apply {
                hex.corners.forEachIndexed { i, corner ->
                    val p = at(corner)
                    if (i == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
                }
                close()
            }
            drawPath(outline, color, style = Stroke(width = 3f * d, join = StrokeJoin.Round))
        }
    }
}

/** The pin of a place: the dashed circle mark. The outline of the radius is drawn on the canvas. */
@Composable
private fun PlacePin(place: MapPlace, viewport: MapViewport, onClick: () -> Unit) {
    val at = viewport.offset(place.position)
    if (!viewport.contains(at, 48f)) return
    Box(Modifier.offset(at.x.dp - PIN_HIT / 2, at.y.dp - PIN_HIT / 2)) {
        CellPin(shape = CellPinShape.Place, label = place.name, onClick = onClick)
    }
}

/**
 * The mark of an incident on the map. A likely attack is a filled rounded square in the mark hue,
 * a worth-a-look incident is the same square as an outline, and an information incident is a small
 * neutral outline. The shape says it, so colour is not the only sign.
 */
@Composable
internal fun IncidentMark(
    verdict: Verdict,
    description: String,
    mark: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val tap = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Box(
        modifier = modifier
            .size(INCIDENT_SIZE)
            .semantics {
                role = if (onClick != null) Role.Button else Role.Image
                contentDescription = description
            }
            .then(tap),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(INCIDENT_MARK)) {
            val side = size.minDimension
            val corner = CornerRadius(side * 0.3f)
            when (verdict) {
                Verdict.LIKELY_ATTACK -> {
                    drawRoundRect(colors.surface1, cornerRadius = corner, size = Size(side, side))
                    val inset = 1.5.dp.toPx()
                    drawRoundRect(
                        mark,
                        topLeft = Offset(inset, inset),
                        size = Size(side - 2 * inset, side - 2 * inset),
                        cornerRadius = corner,
                    )
                }
                Verdict.WORTH_A_LOOK -> {
                    val stroke = 2.2.dp.toPx()
                    drawRoundRect(
                        mark,
                        topLeft = Offset(stroke / 2, stroke / 2),
                        size = Size(side - stroke, side - stroke),
                        cornerRadius = corner,
                        style = Stroke(width = stroke),
                    )
                }
                Verdict.INFO -> {
                    val stroke = 1.6.dp.toPx()
                    val shrink = side * 0.2f
                    drawRoundRect(
                        colors.text2,
                        topLeft = Offset(shrink, shrink),
                        size = Size(side - 2 * shrink, side - 2 * shrink),
                        cornerRadius = corner,
                        style = Stroke(width = stroke),
                    )
                }
            }
        }
    }
}
