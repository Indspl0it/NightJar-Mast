package dev.nightjar.mast.downloader.tiles.plan

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random

/**
 * Snaps boxes onto a fixed degree grid. A request then reveals only the grid box, never the exact position.
 * The step must be a power of two in degrees (1, 0.5, 0.25) so that all grid maths is exact.
 */
public object GridSnapper {
    /** Grid step of a wide box, in degrees. */
    public const val WIDE_STEP_DEGREES: Double = 1.0

    /** A wide box is at least this many grid cells on each side. */
    public const val WIDE_MIN_CELLS: Int = 2

    /**
     * Snaps [box] outward to the [stepDegrees] grid. The result contains [box] and has at least
     * [minCells] cells on each side. When the box touches a pole or the antimeridian, the extra
     * cells go on the other side.
     */
    public fun snapOutward(box: GeoBox, stepDegrees: Double, minCells: Int): GeoBox {
        require(isValidStep(stepDegrees)) { "Step must be a power of two up to 1 degree." }
        require(minCells >= 1) { "Minimum cell count must be at least 1." }
        val lat = fit(
            lo = floor(box.south / stepDegrees).toLong(),
            hi = ceil(box.north / stepDegrees).toLong(),
            minCells = minCells,
            limit = cellLimit(GeoBox.MAX_LAT, stepDegrees),
        )
        val lon = fit(
            lo = floor(box.west / stepDegrees).toLong(),
            hi = ceil(box.east / stepDegrees).toLong(),
            minCells = minCells,
            limit = cellLimit(GeoBox.MAX_LON, stepDegrees),
        )
        return toBox(lat, lon, stepDegrees)
    }

    /** Snaps a wide box to the 1 degree grid, at least 2 x 2 cells. */
    public fun snapWide(box: GeoBox): GeoBox = snapOutward(box, WIDE_STEP_DEGREES, WIDE_MIN_CELLS)

    /**
     * Proposes a box around a coarse position: a block of [cells] x [cells] grid cells of [stepDegrees]
     * that contains the point. The position stays on the phone. Only the returned grid box is sent.
     * The block is one of the [cells] x [cells] valid placements, chosen with [random], so the box
     * does not show on which side of its centre the point lies. [cells] must be even.
     */
    public fun proposeAround(
        lat: Double,
        lon: Double,
        stepDegrees: Double = WIDE_STEP_DEGREES,
        cells: Int = WIDE_MIN_CELLS,
        random: Random = Random.Default,
    ): GeoBox {
        require(isValidStep(stepDegrees)) { "Step must be a power of two up to 1 degree." }
        require(cells >= 2 && cells % 2 == 0) { "Cell count must be even and at least 2." }
        require(lat.isFinite() && lon.isFinite()) { "Position must be finite." }
        require(lat in -GeoBox.MAX_LAT..GeoBox.MAX_LAT && lon in -GeoBox.MAX_LON..GeoBox.MAX_LON) {
            "Position is out of range."
        }
        val latStart = floor(lat / stepDegrees).toLong() - random.nextInt(cells)
        val lonStart = floor(lon / stepDegrees).toLong() - random.nextInt(cells)
        val latCells = fit(latStart, latStart + cells, cells, cellLimit(GeoBox.MAX_LAT, stepDegrees))
        val lonCells = fit(lonStart, lonStart + cells, cells, cellLimit(GeoBox.MAX_LON, stepDegrees))
        return toBox(latCells, lonCells, stepDegrees)
    }

    private fun cellLimit(maxDegrees: Double, step: Double): LongRange =
        floor(-maxDegrees / step).toLong()..ceil(maxDegrees / step).toLong()

    private fun toBox(lat: LongRange, lon: LongRange, step: Double): GeoBox = GeoBox(
        south = lat.first * step,
        west = lon.first * step,
        north = lat.last * step,
        east = lon.last * step,
    )

    private fun isValidStep(step: Double): Boolean {
        if (!step.isFinite() || step <= 0.0 || step > 1.0) return false
        val perDegree = 1.0 / step
        return perDegree == floor(perDegree) && (perDegree.toLong() and (perDegree.toLong() - 1)) == 0L
    }

    /**
     * Moves the cell range [lo]..[hi] inside [limit] and grows it to [minCells] cells.
     * The result is a range of cell edges: first is the low edge, last is the high edge.
     */
    private fun fit(lo: Long, hi: Long, minCells: Int, limit: LongRange): LongRange {
        var a = lo.coerceIn(limit.first, limit.last)
        var b = hi.coerceIn(limit.first, limit.last)
        val missing = minCells - (b - a)
        if (missing > 0) {
            val addHigh = minOf(missing, limit.last - b)
            b += addHigh
            a = maxOf(limit.first, a - (missing - addHigh))
        }
        return a..b
    }
}
