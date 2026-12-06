package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.area.AreaLearning
import dev.nightjar.mast.baseline.area.AreaProgress
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The network and tracking area of the serving cell of a SIM. */
data class ServingTower(val plmn: String, val tac: Long)

/**
 * The newest position of the phone.
 *
 * @property tsMs When the fix was taken, in UTC epoch milliseconds.
 */
data class AreaPosition(val tsMs: Long, val lat: Double, val lon: Double)

/**
 * The newest position and the location setting, kept in memory so the event path never waits for
 * the database. The wiring feeds it from the location table and the setting. [version] goes up at
 * each change, so a reader can wake on it.
 */
class AreaPositionHolder {
    @Volatile
    private var fix: AreaPosition? = null

    @Volatile
    private var allowed: Boolean = false
    private val versionState = MutableStateFlow(0L)

    /** Goes up at each change of the position or the setting. */
    val version: StateFlow<Long> = versionState.asStateFlow()

    /** Sets the newest fix, or null when there is none or it is not valid. */
    fun setFix(newFix: AreaPosition?) {
        val valid = newFix == null || (
            newFix.tsMs >= 0L &&
                newFix.lat.isFinite() && newFix.lat in -90.0..90.0 &&
                newFix.lon.isFinite() && newFix.lon in -180.0..180.0
            )
        fix = if (valid) newFix else null
        versionState.update { it + 1 }
    }

    /** Sets whether the user allows location use. */
    fun setAllowed(value: Boolean) {
        allowed = value
        versionState.update { it + 1 }
    }

    /** The newest fix when location use is allowed, else null. The caller checks the age. */
    fun current(): AreaPosition? = if (allowed) fix else null
}

/**
 * Tells [AreaLearning] where each SIM is, and keeps the answer for the readers.
 *
 * Each call of [onSignal] reads the SIMs in the phone, builds the area keys of each SIM from the
 * newest position and the serving cell, and notes the visit. The caller calls it when something
 * that can change the answer happens: a bus event, the app comes to the foreground, a new position,
 * a change of the SIM rows. There is no timer. A call that cannot change the answer (same areas,
 * same calendar day) does nothing and does no I/O.
 *
 * - The GPS area is the primary area when location is allowed and the fix is fresh. Otherwise the
 *   tower area is. A visit is noted under both when both are known, so an area stays learned when
 *   GPS is lost later.
 * - A SIM with no known area (no fresh position and no known tracking area) has no progress. The
 *   banner and the confidence cap treat that as unknown, never as learned and never as learning.
 * - A position older than [MAX_FIX_AGE_MS], or more than [MAX_FUTURE_SKEW_MS] in the future, is not
 *   used.
 *
 * @param hashes The ICCID hash of the SIM in each slot index, or null before the SIM rows are read.
 * @param serving The serving network and tracking area of a slot now, or null when not known.
 * @param position The newest position when location is allowed, or null.
 * @param nowMs The clock, in UTC epoch milliseconds.
 */
class AreaLearningTracker(
    private val learning: AreaLearning,
    private val hashes: () -> Map<Int, String>?,
    private val serving: (SimSlot) -> ServingTower?,
    private val position: () -> AreaPosition?,
    private val nowMs: () -> Long,
) {
    private data class Noted(val areas: List<String>, val day: Long)

    private val mutex = Mutex()
    private val lastNoted = HashMap<String, Noted>()
    private val progressState = MutableStateFlow<Map<String, AreaProgress>>(emptyMap())

    /** The learning state of the current area of each SIM, by ICCID hash. A SIM with no entry is unknown. */
    val progress: StateFlow<Map<String, AreaProgress>> = progressState.asStateFlow()

    /** True when the current area of the SIM is learned, false when it is learning, null when not known. */
    fun isLearned(iccidHash: String): Boolean? = progressState.value[iccidHash]?.learned

    /** Reads the SIMs and notes the visits. Safe to call from many coroutines; calls run one at a time. */
    suspend fun onSignal() {
        mutex.withLock {
            val slots = hashes()
            if (slots == null) {
                lastNoted.clear()
                progressState.value = emptyMap()
                return
            }
            val now = nowMs()
            val day = learning.dayOf(now)
            if (day == null) {
                // The clock is not set: nothing can be noted. Keep what is shown.
                return
            }
            val fix = position()?.takeIf { isFresh(it, now) }
            val gps = fix?.let { AreaKey.gps(it.lat, it.lon) }
            val present = slots.filterKeys { it >= 0 }.values.toSet()
            lastNoted.keys.retainAll(present)
            var next = progressState.value.filterKeys { it in present }
            for ((index, hash) in slots) {
                if (index < 0) continue
                val tower = serving(SimSlot(index))?.let { AreaKey.tower(it.plmn, it.tac) }
                val areas = listOfNotNull(gps, tower)
                if (areas.isEmpty()) {
                    // Unknown place: no claim either way.
                    lastNoted.remove(hash)
                    next = next - hash
                    continue
                }
                val noted = Noted(areas.map { it.text }, day)
                if (lastNoted[hash] == noted && hash in next) continue
                val result = learning.observe(hash, now, areas)
                if (result == null) {
                    // The saved days could not be read. The next signal tries again.
                    lastNoted.remove(hash)
                    next = next - hash
                } else {
                    lastNoted[hash] = noted
                    next = next + (hash to result)
                }
            }
            progressState.value = next
        }
    }

    private fun isFresh(fix: AreaPosition, now: Long): Boolean {
        val age = now - fix.tsMs
        return age <= MAX_FIX_AGE_MS && age >= -MAX_FUTURE_SKEW_MS
    }

    companion object {
        /** A fix older than this gives no GPS area. */
        const val MAX_FIX_AGE_MS: Long = 10 * 60_000L

        /** A fix that is more than this far in the future gives no GPS area. */
        const val MAX_FUTURE_SKEW_MS: Long = 60_000L
    }
}
