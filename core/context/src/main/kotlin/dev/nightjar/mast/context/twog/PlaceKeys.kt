package dev.nightjar.mast.context.twog

/**
 * The place key of own-history learning: the geohash of a position with [PRECISION] characters, a
 * cell of about 150 m by 150 m.
 */
object PlaceKeys {
    /** The number of geohash characters. */
    const val PRECISION: Int = 7

    /** A fix older than this gives no place key. */
    const val MAX_FIX_AGE_MS: Long = 10 * 60_000L

    private const val ALPHABET = "0123456789bcdefghjkmnpqrstuvwxyz"
    private const val BITS_PER_CHAR = 5

    /**
     * The place key of [fix] at [nowMs], or null when the fix is older than [MAX_FIX_AGE_MS], is
     * more than one minute in the future, or has a position that is not valid.
     */
    fun of(fix: OwnFix, nowMs: Long): String? {
        if (nowMs - fix.tsMs > MAX_FIX_AGE_MS || fix.tsMs - nowMs > MAX_CLOCK_SKEW_MS) return null
        return geohash(fix.lat, fix.lon, PRECISION)
    }

    /** The geohash of a position, or null when the position is not valid. */
    fun geohash(lat: Double, lon: Double, precision: Int): String? {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (precision <= 0) return null
        var latLow = -90.0
        var latHigh = 90.0
        var lonLow = -180.0
        var lonHigh = 180.0
        val out = StringBuilder(precision)
        var bits = 0
        var value = 0
        var evenBit = true
        while (out.length < precision) {
            if (evenBit) {
                val mid = (lonLow + lonHigh) / 2
                if (lon >= mid) {
                    value = (value shl 1) or 1
                    lonLow = mid
                } else {
                    value = value shl 1
                    lonHigh = mid
                }
            } else {
                val mid = (latLow + latHigh) / 2
                if (lat >= mid) {
                    value = (value shl 1) or 1
                    latLow = mid
                } else {
                    value = value shl 1
                    latHigh = mid
                }
            }
            evenBit = !evenBit
            bits++
            if (bits == BITS_PER_CHAR) {
                out.append(ALPHABET[value])
                bits = 0
                value = 0
            }
        }
        return out.toString()
    }

    private const val MAX_CLOCK_SKEW_MS = 60_000L
}
