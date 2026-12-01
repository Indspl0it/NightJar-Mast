package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonObject
import java.math.BigDecimal
import java.math.RoundingMode

/** What kind of location a field holds. The redaction engine picks its rule from this kind. */
enum class LocationKind {
    /** A learned place key (text). */
    PLACE_KEY,

    /** A latitude or longitude in degrees times 10^7, as an integer. */
    COORDINATE_E7,

    /** A map tile zoom, column or row index, as an integer. */
    TILE_INDEX,

    /** Free text that can hold a location the collector could not split out. */
    FREE_TEXT,
}

/**
 * The fields of each record type that hold a location, for the redaction engine.
 *
 * A field path is a list of keys joined by `.`. A key that ends in `[]` names an array, and the
 * path applies to every element of that array. For example `gates[].place_key` is the `place_key`
 * of every element of `gates`. A field can be JSON null when the value is absent.
 */
object LocationFields {

    val BY_TYPE: Map<String, Map<String, LocationKind>> = mapOf(
        RecordType.INCIDENT to mapOf(
            "gates[].place_key" to LocationKind.PLACE_KEY,
        ),
        RecordType.DOWNLOAD to mapOf(
            "region_box.w_e7" to LocationKind.COORDINATE_E7,
            "region_box.s_e7" to LocationKind.COORDINATE_E7,
            "region_box.e_e7" to LocationKind.COORDINATE_E7,
            "region_box.n_e7" to LocationKind.COORDINATE_E7,
            "tile_z" to LocationKind.TILE_INDEX,
            "tile_x" to LocationKind.TILE_INDEX,
            "tile_y" to LocationKind.TILE_INDEX,
            // A path that is not a tile path stays as stored and can hold coordinates in its query.
            "path" to LocationKind.FREE_TEXT,
        ),
        // The country code stays in the export. The place (a region code or a name) is a location.
        RecordType.ARRIVAL to mapOf(
            "place_name" to LocationKind.FREE_TEXT,
        ),
    )

    /** The location fields of [type], or an empty map when the type has none. */
    fun forType(type: String): Map<String, LocationKind> = BY_TYPE[type].orEmpty()
}

/**
 * A tile path split into a template and its indices. `/tiles/12/2876/1820.pbf?k=abc` gives the
 * template `/tiles/{z}/{x}/{y}.pbf?k=abc` with z 12, x 2876 and y 1820. The query is kept as stored.
 */
internal data class TilePath(val template: String, val z: Long, val x: Long, val y: Long) {
    companion object {
        private const val MAX_ZOOM = 30
        private val TILE = Regex("""^(.*)/(\d{1,10})/(\d{1,10})/(\d{1,10})(\.[A-Za-z0-9]{1,10})?$""")

        /**
         * The tile path, or null when [path] does not end in three index segments, or the indices are
         * not a valid tile (zoom above 30, or a column or row outside the zoom level).
         */
        fun parse(path: String): TilePath? {
            val queryAt = path.indexOf('?')
            val base = if (queryAt < 0) path else path.substring(0, queryAt)
            val query = if (queryAt < 0) "" else path.substring(queryAt)
            val match = TILE.matchEntire(base) ?: return null
            val groups = match.groupValues
            val z = groups[2].toLongOrNull() ?: return null
            val x = groups[3].toLongOrNull() ?: return null
            val y = groups[4].toLongOrNull() ?: return null
            if (z > MAX_ZOOM) return null
            val size = 1L shl z.toInt()
            if (x >= size || y >= size) return null
            return TilePath(groups[1] + "/{z}/{x}/{y}" + groups[5] + query, z, x, y)
        }
    }
}

/** A grid box in degrees times 10^7: west, south, east and north. */
internal data class GridBoxE7(val west: Long, val south: Long, val east: Long, val north: Long) {

    fun toJson(): JsonObject = JsonObject(
        "w_e7" to JsonInt(west),
        "s_e7" to JsonInt(south),
        "e_e7" to JsonInt(east),
        "n_e7" to JsonInt(north),
    )

    companion object {
        private const val MAX_TEXT = 200
        private val LON = BigDecimal(180)
        private val LAT = BigDecimal(90)

        /**
         * Parses the stored "W,S,E,N" text in decimal degrees. Each value is rounded half-even to
         * 10^-7 degree. Returns null for any other form, a longitude outside -180..180, a latitude
         * outside -90..90, or south above north. West may be above east: the box then crosses the
         * 180th meridian.
         */
        fun parse(text: String): GridBoxE7? {
            if (text.length > MAX_TEXT) return null
            val parts = text.split(',')
            if (parts.size != 4) return null
            val values = parts.map { decimal(it.trim()) ?: return null }
            val (w, s, e, n) = values
            if (w.abs() > LON || e.abs() > LON || s.abs() > LAT || n.abs() > LAT || s > n) return null
            return GridBoxE7(e7(w), e7(s), e7(e), e7(n))
        }

        /** Plain decimal text only: an optional sign, digits and an optional fraction. */
        private fun decimal(text: String): BigDecimal? {
            if (text.isEmpty() || text.any { !(it in '0'..'9' || it == '.' || it == '-' || it == '+') }) return null
            return try {
                BigDecimal(text)
            } catch (e: NumberFormatException) {
                null
            }
        }

        private fun e7(degrees: BigDecimal): Long =
            degrees.movePointRight(7).setScale(0, RoundingMode.HALF_EVEN).longValueExact()
    }
}
