package dev.nightjar.mast.downloader.tiles.plan

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.sinh
import kotlin.math.tan

/** A map tile in the XYZ scheme: row 0 is at the top (north). The MBTiles writer flips rows itself. */
public data class TileCoord(val z: Int, val x: Int, val y: Int) {
    init {
        require(z in 0..TileMath.MAX_ZOOM) { "Zoom must be in 0..${TileMath.MAX_ZOOM}." }
        val n = 1 shl z
        require(x in 0 until n && y in 0 until n) { "Tile is outside the grid of zoom $z." }
    }
}

/** An inclusive block of tiles at one zoom level. */
public data class TileRange(val z: Int, val xMin: Int, val xMax: Int, val yMin: Int, val yMax: Int) {
    /** Number of tiles in the block. */
    public val count: Long get() = (xMax - xMin + 1).toLong() * (yMax - yMin + 1).toLong()
}

/** Web Mercator tile maths for box planning. */
public object TileMath {
    /** Highest zoom this planner accepts. */
    public const val MAX_ZOOM: Int = 22

    /** Web Mercator does not reach the poles. Latitudes beyond this limit are clamped. */
    public const val MAX_MERCATOR_LAT: Double = 85.05112878

    /** A plan larger than this many tiles is refused. */
    public const val MAX_PLAN_TILES: Long = 250_000L

    // Absorbs floating-point noise when an edge sits exactly on a tile border.
    private const val EDGE_EPSILON = 1e-9

    /** The block of tiles at zoom [z] that covers [box]. A box that only touches a tile border does not add that tile. */
    public fun rangeFor(box: GeoBox, z: Int): TileRange {
        require(z in 0..MAX_ZOOM) { "Zoom must be in 0..$MAX_ZOOM." }
        val last = (1 shl z) - 1
        val xMin = floor(lonToX(box.west, z) + EDGE_EPSILON).toInt().coerceIn(0, last)
        val xMax = (ceil(lonToX(box.east, z) - EDGE_EPSILON).toInt() - 1).coerceIn(xMin, last)
        val yMin = floor(latToY(box.north, z) + EDGE_EPSILON).toInt().coerceIn(0, last)
        val yMax = (ceil(latToY(box.south, z) - EDGE_EPSILON).toInt() - 1).coerceIn(yMin, last)
        return TileRange(z, xMin, xMax, yMin, yMax)
    }

    /** Number of tiles that cover [box] over [zooms]. */
    public fun countFor(box: GeoBox, zooms: IntRange): Long = zooms.sumOf { rangeFor(box, it).count }

    /** All tiles that cover [box] over [zooms], in zoom then row order. */
    public fun enumerate(box: GeoBox, zooms: IntRange): List<TileCoord> {
        val total = countFor(box, zooms)
        require(total <= MAX_PLAN_TILES) { "Plan is too large: $total tiles." }
        val out = ArrayList<TileCoord>(total.toInt())
        for (z in zooms) {
            val r = rangeFor(box, z)
            for (y in r.yMin..r.yMax) {
                for (x in r.xMin..r.xMax) out.add(TileCoord(z, x, y))
            }
        }
        return out
    }

    /** The geographic bounds of the block [range]: the outer edges of its tiles. */
    public fun boundsOf(range: TileRange): GeoBox = GeoBox(
        south = yToLat(range.yMax + 1, range.z),
        west = xToLon(range.xMin, range.z),
        north = yToLat(range.yMin, range.z),
        east = xToLon(range.xMax + 1, range.z),
    )

    /**
     * Number of tiles over [zooms] that touch the circle of the circle box [box] (see [CircleArea]).
     * It counts the tiles of [enumerateCircle].
     */
    public fun countCircle(box: GeoBox, zooms: IntRange): Long = zooms.sumOf { circleTiles(box, it).size.toLong() }

    /**
     * All tiles over [zooms] that touch the circle of the circle box [box], in zoom then row order.
     * A tile touches the circle when its nearest point to the centre is within [CircleArea.PLAN_RADIUS_KM].
     */
    public fun enumerateCircle(box: GeoBox, zooms: IntRange): List<TileCoord> {
        val out = ArrayList<TileCoord>()
        for (z in zooms) {
            out.addAll(circleTiles(box, z))
            require(out.size <= MAX_PLAN_TILES) { "Plan is too large: ${out.size} tiles." }
        }
        return out
    }

    private fun circleTiles(box: GeoBox, z: Int): List<TileCoord> {
        val centreLat = CircleArea.centreLat(box)
        val centreLon = CircleArea.centreLon(box)
        val range = rangeFor(box, z)
        val out = ArrayList<TileCoord>()
        for (y in range.yMin..range.yMax) {
            val tileNorth = yToLat(y, z)
            val tileSouth = yToLat(y + 1, z)
            val nearLat = centreLat.coerceIn(tileSouth, tileNorth)
            for (x in range.xMin..range.xMax) {
                val nearLon = centreLon.coerceIn(xToLon(x, z), xToLon(x + 1, z))
                if (CircleArea.distanceKm(centreLat, centreLon, nearLat, nearLon) <= CircleArea.PLAN_RADIUS_KM) {
                    out.add(TileCoord(z, x, y))
                }
            }
        }
        return out
    }

    private fun xToLon(x: Int, z: Int): Double = x.toDouble() / (1 shl z) * 360.0 - 180.0

    private fun yToLat(y: Int, z: Int): Double {
        val n = PI - 2.0 * PI * y.toDouble() / (1 shl z)
        return Math.toDegrees(atan(sinh(n)))
    }

    private fun lonToX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * (1 shl z)

    private fun latToY(lat: Double, z: Int): Double {
        val rad = lat.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT) * PI / 180.0
        return (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * (1 shl z)
    }
}
