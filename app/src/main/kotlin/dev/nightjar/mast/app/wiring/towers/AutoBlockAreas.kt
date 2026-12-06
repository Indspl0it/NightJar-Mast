package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.app.wiring.baseline.AreaLearningTracker
import dev.nightjar.mast.app.wiring.baseline.AreaPosition
import dev.nightjar.mast.app.wiring.baseline.ServingTower
import dev.nightjar.mast.core.api.model.AreaKey

/**
 * The area keys of the place where the phone is, for the automatic tower block. It uses the same
 * definition of an area as the area learning ([AreaKey]), so both talk about the same place.
 */
object AutoBlockAreas {
    /**
     * The keys, primary first: the GPS area when [fix] is fresh, then the tower area of each serving
     * tower. An empty list means the place is not known. A fix older than
     * [AreaLearningTracker.MAX_FIX_AGE_MS], or too far in the future, gives no GPS area.
     *
     * @param nowMs the clock, in UTC epoch milliseconds.
     * @param fix the newest position when location is allowed, or null.
     * @param towers the serving tower of each SIM that has one.
     */
    fun compute(nowMs: Long, fix: AreaPosition?, towers: List<ServingTower>): List<AreaKey> {
        val gps = fix
            ?.takeIf { nowMs - it.tsMs <= AreaLearningTracker.MAX_FIX_AGE_MS && nowMs - it.tsMs >= -AreaLearningTracker.MAX_FUTURE_SKEW_MS }
            ?.let { AreaKey.gps(it.lat, it.lon) }
        val serving = towers.mapNotNull { AreaKey.tower(it.plmn, it.tac) }
        return (listOfNotNull(gps) + serving).distinct()
    }
}
