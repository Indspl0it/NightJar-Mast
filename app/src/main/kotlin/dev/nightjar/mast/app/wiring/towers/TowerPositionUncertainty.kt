package dev.nightjar.mast.app.wiring.towers

import kotlin.math.ceil

/**
 * The radius of the uncertainty circle around a tower position, for the tower page ("position +/- n
 * km") and the selected cell on the map.
 *
 * The position of a tower is the centroid of the own location fixes while the phone was served by
 * it. The stored range is the spread of those fixes around the centroid, at least the accuracy of
 * the fixes (see [CellPositionMath.merge]). It tells how well the phone's own history fixes the
 * position. It does not tell where the antenna stands: the circle is an estimate from this phone's
 * history only.
 */
internal object TowerPositionUncertainty {

    /** The largest radius that the map draws, in metres. It matches the largest stored range. */
    const val MAX_UNCERTAINTY_M: Int = 100_000

    /**
     * The radius in whole metres, rounded up, or null when the tower has no position or the stored
     * range is not known or not a valid number.
     */
    fun metres(lat: Double?, lon: Double?, rangeM: Double?): Int? {
        if (lat == null || lon == null || !lat.isFinite() || !lon.isFinite()) return null
        if (rangeM == null || !rangeM.isFinite() || rangeM < 0.0) return null
        return ceil(rangeM).coerceAtMost(MAX_UNCERTAINTY_M.toDouble()).toInt()
    }
}
