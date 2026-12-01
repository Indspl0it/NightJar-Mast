package dev.nightjar.mast.ui.map.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.ui.map.vm.MapCell
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

/** Where the map looks: the centre and the zoom level (web map tile levels). */
@Immutable
internal data class ViewCamera(val lat: Double, val lon: Double, val zoom: Int) {
    val centre: MapPosition
        get() = MapPosition(lat, lon)
}

/** The zoom levels of the map. */
internal object MapZoom {
    const val MIN: Int = 3
    const val MAX: Int = 18
    const val DEFAULT: Int = 14

    /** The level at which a single point shows after a move to it. */
    const val FOCUS: Int = 16

    /** Pins group into clusters below this level. */
    const val CLUSTER_BELOW: Int = 16

    fun clamp(zoom: Int): Int = zoom.coerceIn(MIN, MAX)
}

private const val METRES_PER_DEGREE = 111_320.0
private const val MIN_COS = 0.01

/**
 * Turns positions into dp positions in a box of [widthDp] x [heightDp], and back. The map is flat
 * around the camera: a local projection, right for the size of one screen.
 *
 * @param bottomInsetDp The height at the bottom that the sheet covers. The camera centre sits in the
 *   middle of the part above it.
 */
internal class MapViewport(
    val camera: ViewCamera,
    val widthDp: Float,
    val heightDp: Float,
    val bottomInsetDp: Float = 0f,
) {
    /** Metres that one dp covers at the camera centre. */
    val metresPerDp: Double = dev.nightjar.mast.ui.map.ui.metresPerDp(camera.zoom, camera.lat)

    private val cosLat: Double = cos(Math.toRadians(camera.lat)).coerceAtLeast(MIN_COS)
    private val centreX: Float = widthDp / 2f
    private val centreY: Float = (heightDp - bottomInsetDp).coerceAtLeast(0f) / 2f

    /** The x of [lon] in dp. */
    fun x(lon: Double): Float = (centreX + (lon - camera.lon) * METRES_PER_DEGREE * cosLat / metresPerDp).toFloat()

    /** The y of [lat] in dp. */
    fun y(lat: Double): Float = (centreY - (lat - camera.lat) * METRES_PER_DEGREE / metresPerDp).toFloat()

    /** The dp position of [position]. */
    fun offset(position: MapPosition): Offset = Offset(x(position.lon), y(position.lat))

    /** The position under the dp point ([xDp], [yDp]), kept on the earth. */
    fun position(xDp: Float, yDp: Float): MapPosition {
        val lat = camera.lat - (yDp - centreY) * metresPerDp / METRES_PER_DEGREE
        val lon = camera.lon + (xDp - centreX) * metresPerDp / (METRES_PER_DEGREE * cosLat)
        return MapPosition(lat.coerceIn(-MAX_LAT, MAX_LAT), lon.coerceIn(-MAX_LON, MAX_LON))
    }

    /** The length in dp of [metres] at the camera centre. */
    fun metresToDp(metres: Double): Float = (metres / metresPerDp).toFloat()

    /** True when [point] lies inside the box, with [marginDp] around it. */
    fun contains(point: Offset, marginDp: Float = 0f): Boolean =
        point.x >= -marginDp && point.x <= widthDp + marginDp && point.y >= -marginDp && point.y <= heightDp + marginDp

    /** The camera after the map moved by ([dxDp], [dyDp]) under the finger. */
    fun panned(dxDp: Float, dyDp: Float): ViewCamera {
        val lat = camera.lat + dyDp * metresPerDp / METRES_PER_DEGREE
        val lon = camera.lon - dxDp * metresPerDp / (METRES_PER_DEGREE * cosLat)
        return camera.copy(lat = lat.coerceIn(-MAX_LAT, MAX_LAT), lon = lon.coerceIn(-MAX_LON, MAX_LON))
    }

    private companion object {
        const val MAX_LAT = 85.0
        const val MAX_LON = 180.0
    }
}

/** One pin or one cluster on the screen. */
@Immutable
internal data class PinGroup(val cells: List<MapCell>, val at: Offset) {
    val isCluster: Boolean
        get() = cells.size > 1
}

/** The size of the cluster grid in dp: pins closer than this group. */
internal const val CLUSTER_GRID_DP = 52f

/**
 * Groups the cells that are on screen. Below [MapZoom.CLUSTER_BELOW], cells that fall in the same
 * [gridDp] square join one group at their average position. From that level on, every cell is alone.
 * A cell with no position, and a cell outside the box (with a margin), is left out.
 */
internal fun groupPins(
    cells: List<MapCell>,
    viewport: MapViewport,
    gridDp: Float = CLUSTER_GRID_DP,
    marginDp: Float = 40f,
): List<PinGroup> {
    val visible = cells.mapNotNull { cell ->
        val position = cell.position ?: return@mapNotNull null
        val at = viewport.offset(position)
        if (viewport.contains(at, marginDp)) cell to at else null
    }
    if (viewport.camera.zoom >= MapZoom.CLUSTER_BELOW) return visible.map { (cell, at) -> PinGroup(listOf(cell), at) }
    val buckets = LinkedHashMap<Pair<Int, Int>, MutableList<Pair<MapCell, Offset>>>()
    for (entry in visible) {
        val key = floor(entry.second.x / gridDp).toInt() to floor(entry.second.y / gridDp).toInt()
        buckets.getOrPut(key) { ArrayList() }.add(entry)
    }
    return buckets.values.map { group ->
        val x = group.sumOf { it.second.x.toDouble() } / group.size
        val y = group.sumOf { it.second.y.toDouble() } / group.size
        PinGroup(group.map { it.first }, Offset(x.toFloat(), y.toFloat()))
    }
}

/**
 * The camera that shows all [points] inside a box of [widthDp] x [heightDp] with [paddingDp] around,
 * at the highest zoom that fits (at most [MapZoom.FOCUS]). Null without points.
 */
internal fun fitCamera(
    points: List<MapPosition>,
    widthDp: Float,
    heightDp: Float,
    bottomInsetDp: Float = 0f,
    paddingDp: Float = 48f,
): ViewCamera? {
    if (points.isEmpty() || widthDp <= 0f || heightDp <= 0f) return null
    val south = points.minOf { it.lat }
    val north = points.maxOf { it.lat }
    val west = points.minOf { it.lon }
    val east = points.maxOf { it.lon }
    val lat = (south + north) / 2.0
    val lon = (west + east) / 2.0
    for (zoom in MapZoom.FOCUS downTo MapZoom.MIN) {
        val view = MapViewport(ViewCamera(lat, lon, zoom), widthDp, heightDp, bottomInsetDp)
        val fits = points.all { point ->
            val at = view.offset(point)
            at.x >= paddingDp && at.x <= widthDp - paddingDp &&
                at.y >= paddingDp && at.y <= heightDp - bottomInsetDp - paddingDp
        }
        if (fits) return ViewCamera(lat, lon, zoom)
    }
    return ViewCamera(lat, lon, MapZoom.MIN)
}

/** Round scale lengths in metres, the last one is the longest. */
private val SCALE_STEPS_M: List<Int> = buildList {
    var base = 1
    repeat(7) {
        add(base)
        add(base * 2)
        add(base * 5)
        base *= 10
    }
}

/**
 * The scale bar: the longest round length that is at most [maxDp] long at the camera centre.
 * Returns the length in metres and its length in dp.
 */
internal fun scaleBar(viewport: MapViewport, maxDp: Float = 96f): Pair<Int, Float> {
    val metres = SCALE_STEPS_M.lastOrNull { viewport.metresToDp(it.toDouble()) <= maxDp } ?: SCALE_STEPS_M.first()
    return metres to viewport.metresToDp(metres.toDouble())
}

/** True when the two cameras show the same view. */
internal fun ViewCamera.sameView(other: ViewCamera): Boolean =
    zoom == other.zoom && abs(lat - other.lat) < EPSILON && abs(lon - other.lon) < EPSILON

private const val EPSILON = 1e-9

/** The zoom level after a pinch of [factor] on top of the earlier [accumulated] factor. */
internal fun zoomAfterPinch(zoom: Int, accumulated: Float, factor: Float): Pair<Int, Float> {
    var level = zoom
    var total = accumulated * factor
    while (total >= PINCH_STEP && level < MapZoom.MAX) {
        level++
        total /= 2f
    }
    while (total <= 1f / PINCH_STEP && level > MapZoom.MIN) {
        level--
        total *= 2f
    }
    return level to total
}

private const val PINCH_STEP = 1.5f
