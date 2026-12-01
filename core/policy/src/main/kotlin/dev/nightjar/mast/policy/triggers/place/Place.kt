package dev.nightjar.mast.policy.triggers.place

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** What a place applies while the phone is inside it. */
sealed interface PlaceTarget {
    /** The values of a protection level, for example Lockdown. */
    data class ToLevel(val level: Level) : PlaceTarget

    /** Values for some features (a shield set). */
    data class ToValues(val values: Map<String, PresetValue>) : PlaceTarget {
        init {
            require(values.isNotEmpty()) { "A shield set needs at least one feature value." }
            require(values.size <= Place.MAX_VALUES) { "At most ${Place.MAX_VALUES} feature values." }
            require(values.keys.all { Place.FEATURE_KEY.matches(it) }) { "A feature ID is not valid." }
        }
    }
}

/**
 * One saved place: a circle around a centre. The place and every fix stay on the phone.
 *
 * @property id the place ID: 1 to 64 characters from `a-z`, `0-9`, `_` and `-`.
 * @property lat the latitude of the centre in degrees.
 * @property lon the longitude of the centre in degrees.
 * @property radiusM the radius in metres, [MIN_RADIUS_M] to [MAX_RADIUS_M]. The default is
 *   [DEFAULT_RADIUS_M].
 * @property enabled false while the user turned the place off.
 * @property name the name that the user typed, or null when the user gave no name. It is never
 *   blank and has at most [MAX_NAME] characters. The screens show it as it is; a place with no name
 *   shows a default label.
 * @property outline the boundary of the place when it is not a circle (a city boundary): the corners
 *   of one closed ring, in order, without the first corner repeated at the end. Null for a circle. For
 *   a place with an outline, [lat] and [lon] are the centre of the outline and [radiusM] is the radius
 *   of the circle with the same area (at least [MIN_RADIUS_M], at most [MAX_RADIUS_M]). The system
 *   proximity alerts only know circles, so the alert uses that circle; a check of a point
 *   ([contains]) uses the exact outline.
 * @property city true when the place is a whole city (added by city search), so the screens say
 *   "City" and not a plain distance.
 */
data class Place(
    val id: String,
    val lat: Double,
    val lon: Double,
    val radiusM: Double = DEFAULT_RADIUS_M,
    val target: PlaceTarget,
    val enabled: Boolean = true,
    val name: String? = null,
    val outline: List<GeoPoint>? = null,
    val city: Boolean = false,
) {
    init {
        require(ID.matches(id)) { "A place ID is 1 to 64 characters from a-z, 0-9, _ and -." }
        require(name == null || (name.isNotBlank() && name.length <= MAX_NAME)) {
            "A place name is 1 to $MAX_NAME characters and not blank."
        }
        require(lat.isFinite() && lat in -MAX_LAT..MAX_LAT) { "The latitude is not valid." }
        require(lon.isFinite() && lon in -MAX_LON..MAX_LON) { "The longitude is not valid." }
        require(radiusM.isFinite() && radiusM in MIN_RADIUS_M..MAX_RADIUS_M) {
            "The radius is $MIN_RADIUS_M to $MAX_RADIUS_M metres."
        }
        require(outline == null || Outline.isValid(outline)) {
            "An outline has $MIN_OUTLINE_POINTS to $MAX_OUTLINE_POINTS valid corners, a span of less than " +
                "${Outline.MAX_SPAN_DEG} degrees and an area."
        }
    }

    /** True when [lat], [lon] is inside the place: inside the outline, or within the radius of a circle. */
    fun contains(lat: Double, lon: Double): Boolean {
        val ring = outline
        return if (ring != null) Outline.contains(ring, lat, lon) else distanceM(lat, lon) <= radiusM
    }

    /** The distance in metres from the centre to [lat], [lon]. */
    fun distanceM(lat: Double, lon: Double): Double = Geo.distanceM(this.lat, this.lon, lat, lon)

    /** True when [other] is the same circle: the same centre and the same radius. */
    fun sameCircleAs(other: Place): Boolean = lat == other.lat && lon == other.lon && radiusM == other.radiusM

    companion object {
        /** A fix with a worse accuracy than this cannot make a place. */
        const val MAX_FIX_ACCURACY_M: Double = 100.0

        const val DEFAULT_RADIUS_M: Double = 250.0
        const val MIN_RADIUS_M: Double = 100.0
        const val MAX_RADIUS_M: Double = 50_000.0

        /** At most this many places are kept. */
        const val MAX_PLACES: Int = 64

        /** At most this many feature values in one shield set. */
        const val MAX_VALUES: Int = 64

        /** The longest place name, in characters. */
        const val MAX_NAME: Int = 40

        /** The fewest and the most corners of an outline. */
        const val MIN_OUTLINE_POINTS: Int = 3
        const val MAX_OUTLINE_POINTS: Int = 256

        /**
         * A place with the outline [ring]: the centre and the radius come from the outline. Returns
         * null when the ring is not valid. An outline larger than the largest circle keeps its exact
         * shape for [contains]; only the alert circle is capped at [MAX_RADIUS_M].
         */
        fun withOutline(
            id: String,
            ring: List<GeoPoint>,
            target: PlaceTarget,
            name: String? = null,
            enabled: Boolean = true,
            city: Boolean = false,
        ): Place? {
            val closed = Outline.dropClosingCorner(ring)
            val simple = Outline.thin(closed, MAX_OUTLINE_POINTS)
            if (!Outline.isValid(simple)) return null
            val centre = Outline.centroid(simple)
            val radius = Outline.equalAreaRadiusM(simple).coerceIn(MIN_RADIUS_M, MAX_RADIUS_M)
            return Place(id, centre.lat, centre.lon, radius, target, enabled, name, simple, city)
        }

        /** The prefix of the IDs that the store gives to new places: `place-1`, `place-2` and so on. */
        const val ID_PREFIX: String = "place-"

        /**
         * [raw] as a place name: trimmed, control characters removed, at most [MAX_NAME] characters.
         * Null when nothing is left.
         */
        fun cleanName(raw: String?): String? {
            if (raw == null) return null
            val plain = raw.filterNot { it.isISOControl() }.trim()
            if (plain.isEmpty()) return null
            if (plain.length <= MAX_NAME) return plain
            // Never cut a character that takes two UTF-16 units (an emoji, for example) in half.
            val end = if (plain[MAX_NAME - 1].isHighSurrogate()) MAX_NAME - 1 else MAX_NAME
            return plain.take(end).trimEnd().ifEmpty { null }
        }

        private const val MAX_LAT: Double = 90.0
        private const val MAX_LON: Double = 180.0

        val ID: Regex = Regex("^[a-z0-9_-]{1,64}$")

        /** The same rule as the feature keys of the presets. */
        val FEATURE_KEY: Regex = Regex("^[a-z][a-z0-9_]{0,63}$")
    }
}

/** Distances on the earth, computed on the phone. */
object Geo {
    /** The mean radius of the earth in metres. */
    private const val EARTH_RADIUS_M: Double = 6_371_008.8

    /** The great-circle distance in metres between two points (haversine). */
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val h = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }
}

/** A point on the earth in degrees. */
data class GeoPoint(val lat: Double, val lon: Double)

/** The maths of an outline: a closed ring of corners. Pure. The ring is small enough for a flat map around its centre. */
object Outline {
    /** The widest an outline may be, in degrees of latitude or longitude. An outline over the 180th meridian is not valid. */
    const val MAX_SPAN_DEG: Double = 20.0

    private const val METRES_PER_DEGREE = 111_320.0

    /** True when [ring] has 3 to 256 valid corners, a small span and an area. */
    fun isValid(ring: List<GeoPoint>): Boolean {
        if (ring.size !in Place.MIN_OUTLINE_POINTS..Place.MAX_OUTLINE_POINTS) return false
        if (ring.any { !it.lat.isFinite() || !it.lon.isFinite() || it.lat !in -90.0..90.0 || it.lon !in -180.0..180.0 }) return false
        if (ring.maxOf { it.lat } - ring.minOf { it.lat } > MAX_SPAN_DEG) return false
        if (ring.maxOf { it.lon } - ring.minOf { it.lon } > MAX_SPAN_DEG) return false
        return areaM2(ring) > 1.0
    }

    /** [ring] without a last corner that repeats the first. */
    fun dropClosingCorner(ring: List<GeoPoint>): List<GeoPoint> =
        if (ring.size > 1 && ring.first() == ring.last()) ring.dropLast(1) else ring

    /** At most [max] corners of [ring], evenly spread. A ring that is short enough stays as it is. */
    fun thin(ring: List<GeoPoint>, max: Int): List<GeoPoint> {
        if (ring.size <= max) return ring
        val out = ArrayList<GeoPoint>(max)
        for (i in 0 until max) out += ring[(i.toLong() * ring.size / max).toInt()]
        return out
    }

    /** True when the point is inside [ring]: even-odd ray casting. A point on an edge may count either way. */
    fun contains(ring: List<GeoPoint>, lat: Double, lon: Double): Boolean {
        var inside = false
        var j = ring.size - 1
        for (i in ring.indices) {
            val a = ring[i]
            val b = ring[j]
            if ((a.lat > lat) != (b.lat > lat)) {
                val crossLon = (b.lon - a.lon) * (lat - a.lat) / (b.lat - a.lat) + a.lon
                if (lon < crossLon) inside = !inside
            }
            j = i
        }
        return inside
    }

    /** The area-weighted centre of [ring]. A ring with no area gives the mean of its corners. */
    fun centroid(ring: List<GeoPoint>): GeoPoint {
        val lat0 = ring.map { it.lat }.average()
        val lon0 = ring.map { it.lon }.average()
        var area2 = 0.0
        var cx = 0.0
        var cy = 0.0
        var j = ring.size - 1
        for (i in ring.indices) {
            val x1 = ring[j].lon - lon0
            val y1 = ring[j].lat - lat0
            val x2 = ring[i].lon - lon0
            val y2 = ring[i].lat - lat0
            val cross = x1 * y2 - x2 * y1
            area2 += cross
            cx += (x1 + x2) * cross
            cy += (y1 + y2) * cross
            j = i
        }
        if (kotlin.math.abs(area2) < 1e-12) return GeoPoint(lat0, lon0)
        return GeoPoint(lat0 + cy / (3 * area2), lon0 + cx / (3 * area2))
    }

    /** The area of [ring] in square metres, on a flat map at the mean latitude. */
    fun areaM2(ring: List<GeoPoint>): Double {
        val lat0 = ring.map { it.lat }.average()
        val kx = METRES_PER_DEGREE * cos(Math.toRadians(lat0))
        var sum = 0.0
        var j = ring.size - 1
        for (i in ring.indices) {
            sum += (ring[j].lon * kx) * (ring[i].lat * METRES_PER_DEGREE) - (ring[i].lon * kx) * (ring[j].lat * METRES_PER_DEGREE)
            j = i
        }
        return kotlin.math.abs(sum) / 2.0
    }

    /** The radius in metres of the circle with the area of [ring]. */
    fun equalAreaRadiusM(ring: List<GeoPoint>): Double = sqrt(areaM2(ring) / Math.PI)
}
