package dev.nightjar.mast.downloader.tiles.plan

/**
 * A latitude/longitude box in degrees. It does not cross the antimeridian: [west] is never above [east].
 * A box with zero width or height is allowed. Snapping makes it larger.
 */
public data class GeoBox(val south: Double, val west: Double, val north: Double, val east: Double) {
    init {
        require(south.isFinite() && north.isFinite() && west.isFinite() && east.isFinite()) {
            "Box edges must be finite."
        }
        require(south in -MAX_LAT..MAX_LAT && north in -MAX_LAT..MAX_LAT) { "Latitude must be in -90..90." }
        require(west in -MAX_LON..MAX_LON && east in -MAX_LON..MAX_LON) { "Longitude must be in -180..180." }
        require(south <= north) { "South must not be above north." }
        require(west <= east) { "West must not be above east." }
    }

    /** True when the point lies inside the box, edges included. */
    public fun contains(lat: Double, lon: Double): Boolean = lat in south..north && lon in west..east

    internal companion object {
        const val MAX_LAT: Double = 90.0
        const val MAX_LON: Double = 180.0
    }
}

/** The kind of a stored tile box. [dbValue] is the value of the pack kind column. */
public enum class BoxKind(public val dbValue: String) {
    /** A wide box of the 1 degree grid. */
    TilesBox("tiles_box"),

    /** An area that the app fetched by itself: the 50 km circle of a new place or the tiles of the shown map area. */
    AutoBox("auto_box"),
}
