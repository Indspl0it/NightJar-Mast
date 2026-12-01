package dev.nightjar.mast.store.read.map

import dev.nightjar.mast.core.api.read.MapPathLimits
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** A point on the earth, in degrees. */
data class GeoPoint(val lat: Double, val lon: Double)

/**
 * A hexagon grid for the 30-day map layer, in pure Kotlin. It replaces an H3 library: the H3
 * native library does not load on phones with 16 KB memory pages, and it has no x86_64 build.
 *
 * How it works:
 * - The grid is a pointy-top axial hex grid of [CELL_EDGE_M] metres per edge (about 1.04 km flat to
 *   flat, about 1.2 km corner to corner).
 * - The earth is projected with a local equirectangular projection around one reference latitude
 *   (a whole degree): `x = R * lon * cos(refLat)`, `y = R * lat`. All cells of one layer use the
 *   same reference latitude, so they tile without gaps. Cells are within a few percent of their
 *   size for a month of travel inside one region. A long trip across latitudes gives cells that
 *   are a little wider or narrower on the ground. That is acceptable for a picture of time on a
 *   network type.
 * - The grid does not wrap at the 180 degree meridian: a cell on each side is a different cell.
 *
 * A cell index is one [Long]: bits 48 to 55 hold `refLat + 90`, bits 24 to 47 hold `q + BIAS` and
 * bits 0 to 23 hold `r + BIAS`. The index is positive and the same cell always has the same index.
 * The reference latitude is in the index, so an index decodes with no other data.
 */
object HexGrid {
    /** The edge of one hexagon in metres. */
    const val CELL_EDGE_M: Double = MapPathLimits.HEX_EDGE_METRES

    /** The largest reference latitude. The projection is not usable at the poles. */
    const val MAX_REF_LAT: Int = 85

    private const val EARTH_RADIUS_M = 6_371_008.8
    private const val BITS = 24
    private const val MASK = (1L shl BITS) - 1
    private const val BIAS = 1 shl (BITS - 1)
    private const val LAT_SHIFT = 2 * BITS
    private const val LAT_BIAS = 90
    private val SQRT3 = sqrt(3.0)

    /** The reference latitude for points around [lat]: a whole degree inside the usable range. */
    fun refLatOf(lat: Double): Int {
        require(lat.isFinite()) { "A latitude must be a finite number: $lat" }
        return lat.roundToInt().coerceIn(-MAX_REF_LAT, MAX_REF_LAT)
    }

    /**
     * The index of the cell that holds the point, in the projection around [refLat].
     *
     * @throws IllegalArgumentException when the point is not on the earth or [refLat] is out of range.
     */
    fun cellOf(refLat: Int, lat: Double, lon: Double): Long {
        require(refLat in -MAX_REF_LAT..MAX_REF_LAT) { "A reference latitude is from -$MAX_REF_LAT to $MAX_REF_LAT: $refLat" }
        require(lat.isFinite() && lat in -90.0..90.0) { "A latitude is from -90 to 90: $lat" }
        require(lon.isFinite() && lon in -180.0..180.0) { "A longitude is from -180 to 180: $lon" }
        val x = EARTH_RADIUS_M * Math.toRadians(lon) * cos(Math.toRadians(refLat.toDouble()))
        val y = EARTH_RADIUS_M * Math.toRadians(lat)
        val fq = (SQRT3 / 3.0 * x - y / 3.0) / CELL_EDGE_M
        val fr = (2.0 / 3.0 * y) / CELL_EDGE_M
        val (q, r) = roundAxial(fq, fr)
        return pack(refLat, q, r)
    }

    /** The reference latitude of the projection of [index]. */
    fun refLatOfCell(index: Long): Int = ((index ushr LAT_SHIFT) and 0xFF).toInt() - LAT_BIAS

    /** The centre of the cell. */
    fun centerOf(index: Long): GeoPoint {
        val refLat = refLatOfCell(index)
        val q = (((index ushr BITS) and MASK).toInt()) - BIAS
        val r = ((index and MASK).toInt()) - BIAS
        val x = CELL_EDGE_M * SQRT3 * (q + r / 2.0)
        val y = CELL_EDGE_M * 1.5 * r
        return unproject(refLat, x, y)
    }

    /** The six corners of the cell, in order around it. */
    fun cornersOf(index: Long): List<GeoPoint> {
        val refLat = refLatOfCell(index)
        val q = (((index ushr BITS) and MASK).toInt()) - BIAS
        val r = ((index and MASK).toInt()) - BIAS
        val cx = CELL_EDGE_M * SQRT3 * (q + r / 2.0)
        val cy = CELL_EDGE_M * 1.5 * r
        return (0 until 6).map { i ->
            val angle = Math.toRadians(60.0 * i - 30.0)
            unproject(refLat, cx + CELL_EDGE_M * cos(angle), cy + CELL_EDGE_M * sin(angle))
        }
    }

    private fun unproject(refLat: Int, x: Double, y: Double): GeoPoint {
        val lat = Math.toDegrees(y / EARTH_RADIUS_M).coerceIn(-90.0, 90.0)
        val lon = Math.toDegrees(x / (EARTH_RADIUS_M * cos(Math.toRadians(refLat.toDouble())))).coerceIn(-180.0, 180.0)
        return GeoPoint(lat, lon)
    }

    private fun pack(refLat: Int, q: Long, r: Long): Long {
        val qb = q + BIAS
        val rb = r + BIAS
        require(qb in 0..MASK && rb in 0..MASK) { "The point is outside the grid." }
        return ((refLat + LAT_BIAS).toLong() shl LAT_SHIFT) or (qb shl BITS) or rb
    }

    /** Rounds fractional axial coordinates to the nearest cell by cube rounding. */
    private fun roundAxial(fq: Double, fr: Double): Pair<Long, Long> {
        val fy = -fq - fr
        var rx = fq.roundToLong()
        val ry = fy.roundToLong()
        var rz = fr.roundToLong()
        val dx = abs(rx - fq)
        val dy = abs(ry - fy)
        val dz = abs(rz - fr)
        // The coordinate with the largest rounding error is rebuilt from the other two. When that is
        // the middle one (y), the axial pair (x, z) does not change.
        if (dx > dy && dx > dz) {
            rx = -ry - rz
        } else if (dy <= dz) {
            rz = -rx - ry
        }
        return rx to rz
    }
}
