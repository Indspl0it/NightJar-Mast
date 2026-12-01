package dev.nightjar.mast.context.twog

import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord

/**
 * One position fix of this phone.
 *
 * @property tsMs the fix time, wall-clock milliseconds.
 * @property lat the latitude in degrees.
 * @property lon the longitude in degrees.
 */
data class OwnFix(val tsMs: Long, val lat: Double, val lon: Double)

/**
 * The phone's own position, for the place key. The app binds it to the recorder's location fixes
 * and to Settings, Your data, Use location. The position stays on the phone.
 */
interface OwnPositionSource {
    /** True when Settings, Your data, Use location is on. A failed read throws. */
    suspend fun locationUseOn(): Boolean

    /** The latest own position fix, or null when there is none. A failed read throws. */
    suspend fun latestFix(): OwnFix?
}

/**
 * The `two_g_presence` rows. The app binds it to the store's 2G presence table. A failed read or
 * write throws.
 */
interface TwoGPresenceRecords {
    /** The row of [plmn] at [placeKey], or null when there is none. */
    suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord?

    /** Inserts or replaces the row of the record's network and place. */
    suspend fun put(record: TwoGPresenceRecord)
}
