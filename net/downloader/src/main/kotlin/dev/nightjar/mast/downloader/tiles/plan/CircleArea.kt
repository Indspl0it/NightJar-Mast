package dev.nightjar.mast.downloader.tiles.plan

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The map area around the phone: a circle of [RADIUS_KM] around the position, for zoom 0 to
 * [SOURCE_MAX_ZOOM].
 *
 * A request must not show the exact position. So the centre snaps to a grid of [SNAP_STEP_DEGREES]
 * (about 7 km) and the planned radius is [PLAN_RADIUS_KM]: [RADIUS_KM] plus the largest distance
 * from a position to its grid point. The position is then always at least [RADIUS_KM] from the edge,
 * and the tiles reveal only the grid point.
 *
 * A stored box is a circle box when its edges are the bounds of such a circle (see [isCircleBox]).
 * The fetch plan of a circle box holds only the tiles that touch the circle. Any other box is a
 * plain rectangle. The shape is found from the edges, so no extra column is needed.
 */
public object CircleArea {
    /** The radius around the phone that the map always covers: 50 km. */
    public const val RADIUS_KM: Double = 50.0

    /** Grid step of the circle centre, in degrees. A power of two, so the maths is exact. */
    public const val SNAP_STEP_DEGREES: Double = 0.0625

    /** [RADIUS_KM] plus the largest snap distance (about 4.9 km), rounded up: 55 km. */
    public const val PLAN_RADIUS_KM: Double = 55.0

    /**
     * The highest zoom of the tile source. The OpenMapTiles schema has no tiles above zoom 14; the
     * map draws the zoom 14 tiles larger for a closer view.
     */
    public const val SOURCE_MAX_ZOOM: Int = 14

    /** Zoom range of a circle: the whole range of the source. */
    public val ZOOMS: IntRange = 0..SOURCE_MAX_ZOOM

    private const val KM_PER_DEGREE = 111.32
    private const val EARTH_RADIUS_KM = 6_371.0088
    private const val MIN_COS = 0.01
    private const val MAX_LAT = 90.0
    private const val MAX_LON = 180.0
    private const val SHAPE_EPSILON_DEGREES = 1e-6

    /** The bounds of the circle around the grid point nearest to [lat], [lon]. */
    public fun boundsAround(lat: Double, lon: Double): GeoBox {
        require(lat.isFinite() && lon.isFinite() && lat in -MAX_LAT..MAX_LAT && lon in -MAX_LON..MAX_LON) {
            "Position is not valid."
        }
        val centreLat = snap(lat).coerceIn(-MAX_LAT, MAX_LAT)
        val centreLon = snap(lon).coerceIn(-MAX_LON, MAX_LON)
        val dLat = halfHeightDegrees()
        val dLon = halfWidthDegrees(centreLat)
        return GeoBox(
            south = (centreLat - dLat).coerceAtLeast(-MAX_LAT),
            west = (centreLon - dLon).coerceAtLeast(-MAX_LON),
            north = (centreLat + dLat).coerceAtMost(MAX_LAT),
            east = (centreLon + dLon).coerceAtMost(MAX_LON),
        )
    }

    /**
     * True when [box] is the bounds of a circle that [boundsAround] gives: the centre is on the grid
     * and the edges are not cut at a pole or at the antimeridian.
     */
    public fun isCircleBox(box: GeoBox): Boolean {
        val centreLat = (box.south + box.north) / 2
        val centreLon = (box.west + box.east) / 2
        if (!onGrid(centreLat) || !onGrid(centreLon)) return false
        return abs(box.north - box.south - 2 * halfHeightDegrees()) < SHAPE_EPSILON_DEGREES &&
            abs(box.east - box.west - 2 * halfWidthDegrees(centreLat)) < SHAPE_EPSILON_DEGREES
    }

    /** The latitude of the centre of a circle box. Only meaningful when [isCircleBox] is true. */
    public fun centreLat(box: GeoBox): Double = (box.south + box.north) / 2

    /** The longitude of the centre of a circle box. Only meaningful when [isCircleBox] is true. */
    public fun centreLon(box: GeoBox): Double = (box.west + box.east) / 2

    /**
     * True when the point is inside the area of [box]: the circle for a circle box, the rectangle for
     * any other box.
     */
    public fun contains(box: GeoBox, lat: Double, lon: Double): Boolean {
        if (!box.contains(lat, lon)) return false
        if (!isCircleBox(box)) return true
        return distanceKm(centreLat(box), centreLon(box), lat, lon) <= PLAN_RADIUS_KM
    }

    /** The great-circle distance between two points, in kilometres. */
    public fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 2 * EARTH_RADIUS_KM * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    private fun snap(value: Double): Double = round(value / SNAP_STEP_DEGREES) * SNAP_STEP_DEGREES

    private fun onGrid(value: Double): Boolean {
        val steps = value / SNAP_STEP_DEGREES
        return abs(steps - round(steps)) * SNAP_STEP_DEGREES < SHAPE_EPSILON_DEGREES
    }

    private fun halfHeightDegrees(): Double = PLAN_RADIUS_KM / KM_PER_DEGREE

    private fun halfWidthDegrees(lat: Double): Double =
        PLAN_RADIUS_KM / (KM_PER_DEGREE * cos(Math.toRadians(lat)).coerceAtLeast(MIN_COS))
}
