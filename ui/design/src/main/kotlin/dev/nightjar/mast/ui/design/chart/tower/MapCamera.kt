package dev.nightjar.mast.ui.design.chart.tower

import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A point on the earth in degrees (WGS 84).
 *
 * @property latitude from −85.05 to 85.05 degrees, the range of the Web Mercator map.
 * @property longitude from −180 to 180 degrees.
 */
@Immutable
data class GeoPoint(val latitude: Double, val longitude: Double) {
    init {
        require(latitude.isFinite() && latitude in -MAX_LATITUDE..MAX_LATITUDE) { "Latitude out of the map range" }
        require(longitude.isFinite() && longitude in -180.0..180.0) { "Longitude out of range" }
    }

    companion object {
        /** The largest latitude of the Web Mercator map. */
        const val MAX_LATITUDE: Double = 85.05112878
    }
}

/**
 * What part of the map is on screen: the point at the centre of the view and the ground distance of
 * one dp at that point. North is up.
 *
 * The overlay and the base map must use the same camera. The base map in the map module sets its
 * camera from these two values, so the overlay lines up with the streets under it.
 *
 * @property centre the point at the centre of the view.
 * @property metresPerDp ground metres per dp at [centre]. Larger values show more area.
 */
@Immutable
data class MapCamera(val centre: GeoPoint, val metresPerDp: Double) {
    init {
        require(metresPerDp.isFinite() && metresPerDp > 0.0) { "Metres per dp must be positive" }
    }

    /**
     * The position of [point] in a view of [size] pixels with [pixelsPerDp] pixels per dp. The
     * projection is Web Mercator, as on the base map, so lines and rings stay true at every zoom.
     * A point off the view gets a position outside [size].
     */
    fun toScreen(point: GeoPoint, size: Size, pixelsPerDp: Float): Offset {
        val metresPerPixel = metresPerDp / pixelsPerDp
        val scale = cos(centre.latitude.toRadians()) / metresPerPixel
        var dLon = (point.longitude - centre.longitude).toRadians()
        // The short way round the earth across the date line.
        if (dLon > PI) dLon -= 2 * PI
        if (dLon < -PI) dLon += 2 * PI
        val x = EARTH_RADIUS_M * dLon * scale
        val y = EARTH_RADIUS_M * (mercatorY(point.latitude) - mercatorY(centre.latitude)) * scale
        return Offset(size.width / 2f + x.toFloat(), size.height / 2f - y.toFloat())
    }

    /** The length in pixels of [metres] on the ground at [at], with [pixelsPerDp] pixels per dp. */
    fun metresToPixels(metres: Double, at: GeoPoint, pixelsPerDp: Float): Float {
        val metresPerPixel = metresPerDp / pixelsPerDp
        val stretch = cos(centre.latitude.toRadians()) / cos(at.latitude.toRadians())
        return (metres * stretch / metresPerPixel).toFloat()
    }
}

/** The radius of the Web Mercator sphere in metres (the WGS 84 equator radius). */
internal const val EARTH_RADIUS_M: Double = 6_378_137.0

private fun Double.toRadians(): Double = this * PI / 180.0

private fun mercatorY(latitude: Double): Double = ln(tan(PI / 4 + latitude.toRadians() / 2))

/** Great-circle distance in metres from [from] to [to]. */
internal fun distanceMetres(from: GeoPoint, to: GeoPoint): Double {
    val lat1 = from.latitude.toRadians()
    val lat2 = to.latitude.toRadians()
    val dLat = lat2 - lat1
    val dLon = (to.longitude - from.longitude).toRadians()
    val a = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
    return 2 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt((1 - a).coerceAtLeast(0.0)))
}

/** Initial bearing in degrees from [from] to [to]: 0 is north, 90 is east. */
internal fun bearingDegrees(from: GeoPoint, to: GeoPoint): Double {
    val lat1 = from.latitude.toRadians()
    val lat2 = to.latitude.toRadians()
    val dLon = (to.longitude - from.longitude).toRadians()
    val y = sin(dLon) * cos(lat2)
    val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
    val degrees = atan2(y, x) * 180.0 / PI
    return (degrees + 360.0) % 360.0
}
