package dev.nightjar.mast.ui.map.cell

import dev.nightjar.mast.core.api.model.AreaKey

/**
 * What the cell screen shows for the area of an app mark, in place of the raw key text (for example
 * `gps:ezs42`). Pure, for tests.
 */
internal sealed interface AreaLabel {
    /** The centre of the geohash cell (about 5 km by 5 km) where the phone was. */
    data class Gps(val latitude: Double, val longitude: Double) : AreaLabel

    /** The network and the tracking area code of the serving cell. */
    data class Tower(val plmn: String, val tac: Long) : AreaLabel
}

private const val GEOHASH_ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"
private const val GPS_PREFIX = "gps:"
private const val TOWER_PREFIX = "tower:"
private const val BITS_PER_CHAR = 5

/**
 * The label of this area, or null when the key text has no readable form. It never throws: a text that
 * the area key class did not write gives null and the screen shows no area line.
 */
internal fun AreaKey.label(): AreaLabel? = when (kind) {
    AreaKey.Kind.GPS -> geohashCentre(text.removePrefix(GPS_PREFIX))?.let { (lat, lon) -> AreaLabel.Gps(lat, lon) }
    AreaKey.Kind.TOWER -> {
        val parts = text.removePrefix(TOWER_PREFIX).split(':')
        val tac = parts.getOrNull(1)?.toLongOrNull()
        val plmn = parts.getOrNull(0)
        if (parts.size == 2 && plmn != null && tac != null) AreaLabel.Tower(plmn, tac) else null
    }
}

/** The latitude and longitude of the centre of the geohash cell [hash], or null for a hash that is not valid. */
internal fun geohashCentre(hash: String): Pair<Double, Double>? {
    if (hash.isEmpty()) return null
    var latLow = -90.0
    var latHigh = 90.0
    var lonLow = -180.0
    var lonHigh = 180.0
    var evenBit = true
    for (char in hash) {
        val value = GEOHASH_ALPHABET.indexOf(char)
        if (value < 0) return null
        for (shift in BITS_PER_CHAR - 1 downTo 0) {
            val bit = (value shr shift) and 1
            if (evenBit) {
                val mid = (lonLow + lonHigh) / 2
                if (bit == 1) lonLow = mid else lonHigh = mid
            } else {
                val mid = (latLow + latHigh) / 2
                if (bit == 1) latLow = mid else latHigh = mid
            }
            evenBit = !evenBit
        }
    }
    return ((latLow + latHigh) / 2) to ((lonLow + lonHigh) / 2)
}
