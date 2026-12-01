package dev.nightjar.mast.context.state

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * A saved copy of one context record, so that the context service can start again after an app
 * restart without waiting for every value.
 *
 * The record never holds the home network: [of] removes it, and [restore] never adds it. The home
 * network is kept in memory only.
 *
 * @property record the record, without the home network.
 * @property savedWallMs the wall-clock time of saving, in milliseconds since the Unix epoch.
 * @property savedElapsedNs the elapsed-realtime time of saving, in nanoseconds. The times in
 *   [record] are on the same clock.
 */
data class ContextSnapshot(val record: ContextRecord, val savedWallMs: Long, val savedElapsedNs: Long) {
    init {
        require(record.homePlmn == null) { "A context snapshot never holds the home network." }
    }

    companion object {
        /**
         * A snapshot of [record] at [wallMs] and [elapsedNs]. The home network and the suspect
         * cells (memory only) are left out.
         */
        fun of(record: ContextRecord, wallMs: Long, elapsedNs: Long): ContextSnapshot =
            ContextSnapshot(record.copy(homePlmn = null, suspectCells = null), wallMs, elapsedNs)
    }
}

/**
 * The place where context snapshots are saved. The store module implements it, and the app wires
 * it in. The snapshot stays on the phone.
 */
interface ContextSnapshotStore {
    /** The last saved snapshot of [sim], or null when there is none or it cannot be read. */
    suspend fun load(sim: SimSlot): ContextSnapshot?

    /** Saves [snapshot] in place of the previous one of the same SIM. */
    suspend fun save(snapshot: ContextSnapshot)
}

/** Rebuilds a context record from a saved snapshot. */
object ContextRestore {
    /**
     * Returns the record of [snapshot] on the current clocks, or null when the snapshot cannot be
     * used: it is older than [ContextTiming.SNAPSHOT_MAX_AGE_MS], or it is from the future (the
     * wall clock went back).
     *
     * The elapsed-realtime clock starts again at each boot, so the times are moved by the
     * wall-clock age of the snapshot. Every value that is older than [ContextTiming.STALE_AFTER_NS]
     * at [nowWallMs] is marked stale. The home network stays unknown until the service reads it
     * again.
     */
    fun restore(snapshot: ContextSnapshot, nowWallMs: Long, nowElapsedNs: Long): ContextRecord? {
        val ageMs = nowWallMs - snapshot.savedWallMs
        if (ageMs < 0 || ageMs > ContextTiming.SNAPSHOT_MAX_AGE_MS) return null
        val savedOnNowClock = nowElapsedNs - ageMs * ContextTiming.NS_PER_MS
        val delta = savedOnNowClock - snapshot.savedElapsedNs
        val r = snapshot.record
        fun <T : Any> Stamped<T>?.moved(): Stamped<T>? = this?.let {
            val at = it.atNs + delta
            Stamped(it.value, at, stale = it.stale || nowElapsedNs - at > ContextTiming.STALE_AFTER_NS)
        }
        return r.copy(
            homePlmn = null,
            servingPlmn = r.servingPlmn.moved(),
            netType = r.netType.moved(),
            cellKey = r.cellKey.moved(),
            tac = r.tac.moved(),
            arfcn = r.arfcn.moved(),
            band = r.band.moved(),
            rsrpDbm = r.rsrpDbm.moved(),
            sinrDb = r.sinrDb.moved(),
            roaming = r.roaming.moved(),
            countryMcc = r.countryMcc.moved(),
            twoGPresence = r.twoGPresence.moved(),
            securityState = r.securityState.moved(),
            algorithms = r.algorithms.mapValues { (_, value) -> requireNotNull(value.moved()) },
            registrationState = r.registrationState.moved(),
            lastReject = r.lastReject?.let { it.copy(atNs = it.atNs + delta) },
            disconnects = r.disconnects.map { Disconnect(it.startNs + delta, it.endNs?.plus(delta)) },
            lastLongDisconnect = r.lastLongDisconnect?.let { Disconnect(it.startNs + delta, it.endNs?.plus(delta)) },
            familiarity = r.familiarity.moved(),
            signalHistory = r.signalHistory.map { it.copy(atNs = it.atNs + delta) },
            lastHighNetTypeLossNs = r.lastHighNetTypeLossNs?.plus(delta),
            ownNetTypeChanges = r.ownNetTypeChanges.map { it.copy(atNs = it.atNs + delta) },
            lastAttachTrigger = r.lastAttachTrigger.moved(),
            lastEventNs = r.lastEventNs?.plus(delta),
        )
    }
}
