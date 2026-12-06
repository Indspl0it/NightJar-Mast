package dev.nightjar.mast.downloader.tiles.auto.plan

import dev.nightjar.mast.downloader.tiles.plan.BoxPlanner
import dev.nightjar.mast.downloader.tiles.plan.CircleArea
import dev.nightjar.mast.downloader.tiles.plan.GeoBox
import dev.nightjar.mast.downloader.tiles.plan.TileMath
import dev.nightjar.mast.downloader.tiles.plan.TileRange
import kotlin.math.min

/**
 * One position that the app already received. It is used on the phone only and never stored here.
 * An accuracy of [Double.POSITIVE_INFINITY] means the accuracy is unknown.
 */
public data class LocationFix(val lat: Double, val lon: Double, val accuracyMeters: Double)

/** What the planner decided for one position. */
public sealed interface PlaceDecision {
    /** The position is not used: its accuracy is unknown or worse than [GpsAreaPlanner.MAX_ACCURACY_METERS]. */
    public data object Ignored : PlaceDecision

    /** A stored or planned area already holds the position at every zoom. Nothing to fetch. */
    public data object Covered : PlaceDecision

    /** Fetch the circle around the position, as these separate downloads. */
    public data class Fetch(val parts: List<BoxPlanner.Part>) : PlaceDecision
}

/** One area that is stored or planned: its box and zoom range. Only grid values, never a position. */
public data class StoredArea(val box: GeoBox, val zooms: IntRange)

/**
 * The downloaded and planned area: every stored or planned box, in any state. A box that is still
 * downloading, failed or stopped at the size limit counts as planned, so the same area is never
 * planned twice. It answers point questions only.
 */
public class CoverageIndex(private val areas: List<StoredArea>) {

    /** True when an area holds the point at tile zoom [zoom]. A circle box holds the point inside its circle. */
    public fun covers(lat: Double, lon: Double, zoom: Int): Boolean =
        areas.any { zoom in it.zooms && CircleArea.contains(it.box, lat, lon) }
}

/**
 * Decides when a new place needs an offline map. A position outside the covered area plans the
 * circle of [CircleArea.RADIUS_KM] around it, for the whole zoom range of the tile source, split
 * into separate downloads that stay within the tile host's limits. The circle centre snaps to a
 * grid, so the plan reveals the grid point and never the position.
 */
public object GpsAreaPlanner {

    /** Positions with an accuracy radius above this are ignored: 2 km. */
    public const val MAX_ACCURACY_METERS: Double = 2_000.0

    /** The decision for [fix] against the covered area [coverage]. */
    public fun decide(fix: LocationFix, coverage: CoverageIndex): PlaceDecision {
        if (!fix.accuracyMeters.isFinite() || fix.accuracyMeters < 0 || fix.accuracyMeters > MAX_ACCURACY_METERS) {
            return PlaceDecision.Ignored
        }
        if (!validPoint(fix.lat, fix.lon)) return PlaceDecision.Ignored
        if (coverage.covers(fix.lat, fix.lon, CircleArea.SOURCE_MAX_ZOOM)) return PlaceDecision.Covered
        val box = CircleArea.boundsAround(fix.lat, fix.lon)
        return PlaceDecision.Fetch(BoxPlanner.splitCircle(box, CircleArea.ZOOMS))
    }
}

/**
 * The map area that is on screen: the bounds the camera shows and the tile zoom the map needs.
 * [zoom] is the zoom of the tiles the map draws; a value above [CircleArea.SOURCE_MAX_ZOOM] counts
 * as that zoom, because the source has no tiles above it.
 */
public data class VisibleArea(
    val south: Double,
    val west: Double,
    val north: Double,
    val east: Double,
    val zoom: Int,
)

/** What the planner decided for the area on screen. */
public sealed interface VisibleDecision {
    /** The bounds are not valid, or the area is too large for one download. */
    public data object Ignored : VisibleDecision

    /** Every part of the area on screen is stored or planned. Nothing to fetch. */
    public data object Covered : VisibleDecision

    /** Fetch [zooms] of [box], a block of whole tiles that holds the parts that were not covered. */
    public data class Fetch(val box: GeoBox, val zooms: IntRange) : VisibleDecision
}

/**
 * Plans the tiles of the area on screen, once for each camera-settle event. The area is cut into
 * blocks of [ALIGN_TILES] x [ALIGN_TILES] tiles at the needed zoom. A block counts as covered when
 * its four corners and its centre are in a stored or planned area at that zoom. The blocks that are
 * not covered become one download: the block bounds, for the needed zoom and the [LOWER_ZOOMS] below
 * it, so that a later zoom out finds tiles too. A request reveals whole blocks only.
 */
public object VisibleAreaPlanner {

    /** Side of a block, in tiles. A power of two, so the lower zooms of a block are whole tiles. */
    public const val ALIGN_TILES: Int = 4

    /** How many zoom levels below the needed zoom the download holds too. */
    public const val LOWER_ZOOMS: Int = 2

    /** The most blocks of one decision. A phone screen needs 4 or fewer; more means a wrong size. */
    public const val MAX_BLOCKS: Int = 64

    /** The decision for [area] against the covered area [coverage]. */
    public fun decide(area: VisibleArea, coverage: CoverageIndex): VisibleDecision {
        val values = listOf(area.south, area.west, area.north, area.east)
        if (!values.all { it.isFinite() } || area.south > area.north || area.west > area.east) {
            return VisibleDecision.Ignored
        }
        if (area.south < -MAX_LAT || area.north > MAX_LAT || area.west < -MAX_LON || area.east > MAX_LON) {
            return VisibleDecision.Ignored
        }
        val zoom = area.zoom.coerceIn(0, CircleArea.SOURCE_MAX_ZOOM)
        val range = TileMath.rangeFor(
            GeoBox(
                south = area.south.coerceIn(-TileMath.MAX_MERCATOR_LAT, TileMath.MAX_MERCATOR_LAT),
                west = area.west,
                north = area.north.coerceIn(-TileMath.MAX_MERCATOR_LAT, TileMath.MAX_MERCATOR_LAT),
                east = area.east,
            ),
            zoom,
        )
        val side = 1 shl zoom
        val block = min(ALIGN_TILES, side)
        val x0 = range.xMin / block
        val x1 = range.xMax / block
        val y0 = range.yMin / block
        val y1 = range.yMax / block
        if ((x1 - x0 + 1).toLong() * (y1 - y0 + 1) > MAX_BLOCKS) return VisibleDecision.Ignored

        var missing: TileRange? = null
        for (by in y0..y1) {
            for (bx in x0..x1) {
                val tiles = TileRange(
                    z = zoom,
                    xMin = bx * block,
                    xMax = bx * block + block - 1,
                    yMin = by * block,
                    yMax = by * block + block - 1,
                )
                if (covered(tiles, coverage)) continue
                missing = missing?.let {
                    TileRange(
                        zoom,
                        min(it.xMin, tiles.xMin),
                        maxOf(it.xMax, tiles.xMax),
                        min(it.yMin, tiles.yMin),
                        maxOf(it.yMax, tiles.yMax),
                    )
                } ?: tiles
            }
        }
        val needed = missing ?: return VisibleDecision.Covered
        return VisibleDecision.Fetch(TileMath.boundsOf(needed), (zoom - LOWER_ZOOMS).coerceAtLeast(0)..zoom)
    }

    private fun covered(tiles: TileRange, coverage: CoverageIndex): Boolean {
        val box = TileMath.boundsOf(tiles)
        // A point exactly on a tile edge belongs to the next tile too, so the corners are moved in a little.
        val lat = listOf(box.south + EDGE_INSET * (box.north - box.south), box.north - EDGE_INSET * (box.north - box.south))
        val lon = listOf(box.west + EDGE_INSET * (box.east - box.west), box.east - EDGE_INSET * (box.east - box.west))
        val centre = (box.south + box.north) / 2 to (box.west + box.east) / 2
        val points = lat.flatMap { la -> lon.map { lo -> la to lo } } + centre
        return points.all { (la, lo) -> coverage.covers(la, lo, tiles.z) }
    }

    private const val MAX_LAT = 90.0
    private const val MAX_LON = 180.0
    private const val EDGE_INSET = 0.01
}

private fun validPoint(lat: Double, lon: Double): Boolean =
    lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
