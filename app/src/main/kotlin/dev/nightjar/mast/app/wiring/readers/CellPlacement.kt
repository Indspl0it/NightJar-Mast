package dev.nightjar.mast.app.wiring.readers

import dev.nightjar.mast.core.api.read.PositionSource
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import nightjar.contract.v1.NetType

/** A position to draw for a cell, with where it comes from and the radius where the cell can be. */
internal data class PlacedCell(val lat: Double, val lon: Double, val uncertaintyM: Int, val source: PositionSource)

/**
 * Where the map draws a cell. Pure, for tests.
 *
 * The own tower row holds the centroid of the fixes of this phone while the cell served it. That is
 * where the phone was, not where the tower stands, so it never gives the position of the cell. The order is:
 * 1. The position in downloaded cell data ([PositionSource.DATABASE]).
 * 2. An estimate from the first fix of this phone with the cell: the distance comes from the timing
 *    advance when the radio reports it ([PositionSource.TIMING]), else from the signal strength
 *    ([PositionSource.SIGNAL]), clamped to [MIN_ESTIMATE_M]..[MAX_ESTIMATE_M].
 * 3. Else [DEFAULT_DISTANCE_M] from the first fix ([PositionSource.DEFAULT]).
 * The bearing of an estimate comes from a hash of the cell key, so the cell keeps its place from one
 * launch to the next. An estimate is never a known position: its uncertainty is the distance itself,
 * because the tower can stand anywhere on that circle.
 */
internal object CellPlacement {
    const val MIN_ESTIMATE_M: Int = 300
    const val MAX_ESTIMATE_M: Int = 5_000
    const val DEFAULT_DISTANCE_M: Int = 1_000
    const val DEFAULT_UNCERTAINTY_M: Int = 1_500
    private const val DATABASE_FALLBACK_RANGE_M: Int = 500
    private const val EARTH_RADIUS_M = 6_371_008.8

    /** Metres of distance in one timing advance step, for the network types that report one. */
    private const val GSM_TA_STEP_M = 553.5
    private const val LTE_TA_STEP_M = 78.12

    /** Path loss model: RSRP at [REFERENCE_M] and the loss exponent. */
    private const val REFERENCE_M = 100.0
    private const val REFERENCE_RSRP_DBM = -70.0
    private const val PATH_LOSS_EXPONENT = 3.5

    /** The inputs of [place]. */
    data class Input(
        val cellKey: String,
        val netType: NetType?,
        val databaseLat: Double? = null,
        val databaseLon: Double? = null,
        val databaseRangeM: Int? = null,
        val anchorLat: Double? = null,
        val anchorLon: Double? = null,
        val timingAdvance: Int? = null,
        val signalDbm: Double? = null,
    )

    /** The place of the cell, or null when there is no database position and no fix to start from. */
    fun place(input: Input): PlacedCell? {
        val dbLat = input.databaseLat
        val dbLon = input.databaseLon
        if (dbLat != null && dbLon != null && valid(dbLat, dbLon)) {
            val range = input.databaseRangeM?.takeIf { it >= 0 } ?: DATABASE_FALLBACK_RANGE_M
            return PlacedCell(dbLat, dbLon, range, PositionSource.DATABASE)
        }
        val lat = input.anchorLat ?: return null
        val lon = input.anchorLon ?: return null
        if (!valid(lat, lon)) return null
        val timing = timingDistanceM(input.netType, input.timingAdvance)
        val signal = signalDistanceM(input.signalDbm)
        val (distance, source, uncertainty) = when {
            timing != null -> Triple(timing, PositionSource.TIMING, timing)
            signal != null -> Triple(signal, PositionSource.SIGNAL, signal)
            else -> Triple(DEFAULT_DISTANCE_M, PositionSource.DEFAULT, DEFAULT_UNCERTAINTY_M)
        }
        val (outLat, outLon) = destination(lat, lon, distance.toDouble(), bearingDeg(input.cellKey))
        return PlacedCell(outLat, outLon, uncertainty, source)
    }

    /** The distance from the timing advance, clamped, or null when the radio has none or it is unusable. */
    fun timingDistanceM(netType: NetType?, ta: Int?): Int? {
        if (ta == null || ta < 0) return null
        val step = when (netType) {
            NetType.NET_TYPE_GSM -> GSM_TA_STEP_M
            NetType.NET_TYPE_LTE -> LTE_TA_STEP_M
            else -> return null
        }
        // An LTE value of 1282 or a GSM value of 63 (and above) means "not reported".
        if ((netType == NetType.NET_TYPE_LTE && ta >= 1282) || (netType == NetType.NET_TYPE_GSM && ta > 63)) return null
        return (ta * step).roundToInt().coerceIn(MIN_ESTIMATE_M, MAX_ESTIMATE_M)
    }

    /** The distance from the signal strength by a path loss model, clamped, or null when unusable. */
    fun signalDistanceM(dbm: Double?): Int? {
        if (dbm == null || !dbm.isFinite() || dbm >= 0.0 || dbm < -200.0) return null
        val metres = REFERENCE_M * 10.0.pow((REFERENCE_RSRP_DBM - dbm) / (10.0 * PATH_LOSS_EXPONENT))
        return metres.roundToInt().coerceIn(MIN_ESTIMATE_M, MAX_ESTIMATE_M)
    }

    /** A bearing from 0 to 359 degrees from the cell key: FNV-1a, so it is the same on every launch. */
    fun bearingDeg(cellKey: String): Double {
        var hash = 0x811C9DC5L
        for (b in cellKey.toByteArray(Charsets.UTF_8)) {
            hash = hash xor (b.toLong() and 0xFF)
            hash = (hash * 0x01000193L) and 0xFFFF_FFFFL
        }
        return (hash % 360L).toDouble()
    }

    /** The point [distanceM] from the start on [bearingDeg] (great circle). */
    fun destination(lat: Double, lon: Double, distanceM: Double, bearingDeg: Double): Pair<Double, Double> {
        val ang = distanceM / EARTH_RADIUS_M
        val brg = Math.toRadians(bearingDeg)
        val p1 = Math.toRadians(lat)
        val l1 = Math.toRadians(lon)
        val p2 = asin((sin(p1) * cos(ang) + cos(p1) * sin(ang) * cos(brg)).coerceIn(-1.0, 1.0))
        val l2 = l1 + atan2(sin(brg) * sin(ang) * cos(p1), cos(ang) - sin(p1) * sin(p2))
        var outLon = Math.toDegrees(l2)
        outLon = ((outLon + 540.0) % 360.0) - 180.0
        return Math.toDegrees(p2).coerceIn(-90.0, 90.0) to outLon
    }

    private fun valid(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
}
