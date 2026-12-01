package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.context.twog.TwoGPresenceRecords
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import nightjar.contract.v1.NormalizedEvent

/**
 * The phone's own position in a replay: the newest valid position event of the recording.
 *
 * The app reads the recorder's location fixes, which come from the same position events. A
 * recording holds position events only while Settings, Your data, Use location was on, so the
 * replay reports location use as on. A fix without a wall-clock time, with an invalid flag or with
 * a latitude or longitude out of range is not a position and is skipped.
 */
internal class ReplayPositions : OwnPositionSource {
    private var latest: OwnFix? = null

    /** Takes the position of [event], when it has a valid one. */
    fun observe(event: NormalizedEvent) {
        val position = event.position_observed ?: return
        if (!position.valid || event.ts_wall_ms <= 0L) return
        val lat = position.lat_e7 / E7
        val lon = position.lon_e7 / E7
        if (lat !in -MAX_LAT..MAX_LAT || lon !in -MAX_LON..MAX_LON) return
        val fix = OwnFix(tsMs = event.ts_wall_ms, lat = lat, lon = lon)
        val before = latest
        // A fix older than the one kept (an event out of order) does not replace it.
        if (before == null || fix.tsMs >= before.tsMs) latest = fix
    }

    override suspend fun locationUseOn(): Boolean = true

    override suspend fun latestFix(): OwnFix? = latest

    private companion object {
        const val E7 = 10_000_000.0
        const val MAX_LAT = 90.0
        const val MAX_LON = 180.0
    }
}

/**
 * The `two_g_presence` rows of one replay, in memory. A replay starts with no learned row, as a
 * fresh install does. At most [maxRows] rows are kept; the row used least recently goes first,
 * and [evicted] counts it.
 */
internal class ReplayTwoGRecords(private val maxRows: Int = DEFAULT_MAX_ROWS) : TwoGPresenceRecords {
    private val rows = object : LinkedHashMap<Pair<String, String>, TwoGPresenceRecord>(INITIAL, LOAD, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, TwoGPresenceRecord>?): Boolean {
            val drop = size > maxRows
            if (drop) evicted++
            return drop
        }
    }

    /** Rows removed because [maxRows] were kept. */
    var evicted: Long = 0L
        private set

    init {
        require(maxRows >= 1) { "At least one row: $maxRows" }
    }

    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord? = rows[plmn to placeKey]

    override suspend fun put(record: TwoGPresenceRecord) {
        rows[record.plmn to record.placeKey] = record
    }

    private companion object {
        const val DEFAULT_MAX_ROWS = 10_000
        const val INITIAL = 16
        const val LOAD = 0.75f
    }
}
