package dev.nightjar.mast.core.api.model

/**
 * The key of one area: the place where the phone is.
 *
 * Learning and tower blocking use this one definition, so both talk about the same place.
 *
 * There are two kinds:
 * - [Kind.GPS]: a cell of the geohash grid with [GPS_PRECISION] characters, about 5 km by 5 km. It is
 *   the primary kind. Use it when location is allowed and a fresh position exists.
 * - [Kind.TOWER]: the network and the tracking area code (the location area code on 2G and 3G) of the
 *   serving cell. It is the fallback when no position exists, for example when location is off or the
 *   fix is old. Towers are dense in cities and sparse on highways and in rural areas, so this kind is
 *   a coarser measure of a place than GPS.
 *
 * The text form is stable. It is stored in the database and used as a map key:
 * `gps:<geohash>` and `tower:<mcc>-<mnc>:<tac>`. A value that does not map gives null, never a guess,
 * so an unknown place never joins a known area.
 *
 * Equality is by text. A caller that has both a position and a serving cell can build both keys and
 * note the visit under both ([resolve] gives the primary one).
 *
 * @since apiLevel 1
 */
public class AreaKey private constructor(
    /** The kind of the key. */
    public val kind: Kind,
    /** The stable text form of the key. */
    public val text: String,
) {
    /** The kind of an area key. */
    public enum class Kind {
        /** A cell of the geohash grid. */
        GPS,

        /** The network and tracking area of the serving cell. */
        TOWER,
    }

    override fun equals(other: Any?): Boolean = other is AreaKey && other.text == text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = text

    public companion object {
        /** The number of geohash characters of a GPS area. 5 characters give about 4.9 km by 4.9 km. */
        public const val GPS_PRECISION: Int = 5

        /** The longest text form. */
        public const val MAX_TEXT_LENGTH: Int = 40

        private const val GPS_PREFIX: String = "gps:"
        private const val TOWER_PREFIX: String = "tower:"
        private const val GEOHASH_ALPHABET: String = "0123456789bcdefghjkmnpqrstuvwxyz"
        private const val BITS_PER_CHAR: Int = 5
        private const val MAX_TAC: Long = 0xFF_FFFFL
        private val PLMN_PATTERN: Regex = Regex("[0-9]{3}-[0-9]{2,3}")

        // Values that the standards reserve as "no valid area": 0, 0xFFFE, 0xFFFF and the 24-bit maximum.
        private val RESERVED_TACS: Set<Long> = setOf(0L, 0xFFFEL, 0xFFFFL, MAX_TAC)

        /**
         * The GPS area of a position, or null when the latitude or longitude is not a finite value in
         * its range.
         *
         * @since apiLevel 1
         */
        public fun gps(latitude: Double, longitude: Double): AreaKey? {
            val hash = geohash(latitude, longitude) ?: return null
            return AreaKey(Kind.GPS, GPS_PREFIX + hash)
        }

        /**
         * The tower area of a serving cell, or null when [plmn] is not `MCC-MNC` text (3 digits, then
         * 2 or 3 digits) or [tac] is not known: below 0, above 24 bits, or a reserved value.
         *
         * @since apiLevel 1
         */
        public fun tower(plmn: String, tac: Long): AreaKey? {
            if (!PLMN_PATTERN.matches(plmn)) return null
            if (tac < 0L || tac > MAX_TAC || tac in RESERVED_TACS) return null
            return AreaKey(Kind.TOWER, "$TOWER_PREFIX$plmn:$tac")
        }

        /**
         * The primary area: the GPS area when [latitude] and [longitude] are both given and valid,
         * else the tower area when [plmn] and [tac] are both given and valid, else null.
         *
         * The caller passes a null position when location is not allowed or the fix is too old. A
         * position with a value that is not valid counts as no position, so the answer is the tower
         * area then.
         *
         * @since apiLevel 1
         */
        public fun resolve(latitude: Double?, longitude: Double?, plmn: String?, tac: Long?): AreaKey? {
            val fromGps = if (latitude != null && longitude != null) gps(latitude, longitude) else null
            if (fromGps != null) return fromGps
            return if (plmn != null && tac != null) tower(plmn, tac) else null
        }

        /**
         * The key with the text form [text], or null when the text is not a text form that this class
         * writes. It never throws.
         *
         * @since apiLevel 1
         */
        public fun parse(text: String): AreaKey? {
            if (text.length > MAX_TEXT_LENGTH) return null
            if (text.startsWith(GPS_PREFIX)) {
                val hash = text.substring(GPS_PREFIX.length)
                val valid = hash.length == GPS_PRECISION && hash.all { it in GEOHASH_ALPHABET }
                return if (valid) AreaKey(Kind.GPS, text) else null
            }
            if (text.startsWith(TOWER_PREFIX)) {
                val parts = text.substring(TOWER_PREFIX.length).split(':')
                if (parts.size != 2) return null
                val number = parts[1]
                // Each key has one text form: no sign, no spaces and no leading zero.
                val canonical = number.isNotEmpty() && number.all { it in '0'..'9' } &&
                    (number == "0" || number[0] != '0')
                val tac = if (canonical && number.length <= TAC_DIGITS) number.toLongOrNull() else null
                return if (tac == null) null else tower(parts[0], tac)
            }
            return null
        }

        private const val TAC_DIGITS: Int = 8

        private fun geohash(latitude: Double, longitude: Double): String? {
            val inRange = latitude.isFinite() && longitude.isFinite() &&
                latitude in -90.0..90.0 && longitude in -180.0..180.0
            if (!inRange) return null
            var latLow = -90.0
            var latHigh = 90.0
            var lonLow = -180.0
            var lonHigh = 180.0
            val out = StringBuilder(GPS_PRECISION)
            var bits = 0
            var value = 0
            var evenBit = true
            while (out.length < GPS_PRECISION) {
                value = value shl 1
                if (evenBit) {
                    val mid = (lonLow + lonHigh) / 2
                    if (longitude >= mid) {
                        value = value or 1
                        lonLow = mid
                    } else {
                        lonHigh = mid
                    }
                } else {
                    val mid = (latLow + latHigh) / 2
                    if (latitude >= mid) {
                        value = value or 1
                        latLow = mid
                    } else {
                        latHigh = mid
                    }
                }
                evenBit = !evenBit
                bits++
                if (bits == BITS_PER_CHAR) {
                    out.append(GEOHASH_ALPHABET[value])
                    bits = 0
                    value = 0
                }
            }
            return out.toString()
        }
    }
}
