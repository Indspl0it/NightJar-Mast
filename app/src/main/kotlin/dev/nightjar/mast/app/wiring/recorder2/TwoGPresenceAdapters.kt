package dev.nightjar.mast.app.wiring.recorder2

import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.context.twog.TwoGPresenceRecords
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.location.LocationPrefs
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.TwoGPresenceDao
import dev.nightjar.mast.store.api.TwoGPresenceRow
import kotlinx.coroutines.flow.first
import javax.inject.Inject

/**
 * The 2G presence rows of the learner, in the store's `two_g_presence` table. A failed read or
 * write throws, so the learner never writes over a row that it could not read.
 */
class StoreTwoGPresenceRecords @Inject constructor(
    private val dao: TwoGPresenceDao,
) : TwoGPresenceRecords {
    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord? =
        dao.get(plmn, placeKey)?.let(::toRecord)

    override suspend fun put(record: TwoGPresenceRecord) {
        dao.upsert(toRow(record))
    }

    internal companion object {
        fun toRecord(row: TwoGPresenceRow): TwoGPresenceRecord = TwoGPresenceRecord(
            plmn = row.plmn,
            placeKey = row.placeKey,
            daysSeen = row.daysSeen.coerceAtLeast(0),
            firstDay = row.firstDay,
            lastDay = row.lastDay,
            sibGeranSeen = row.sibGeranSeen,
            lastIncidentMs = row.lastIncidentMs,
        )

        fun toRow(record: TwoGPresenceRecord): TwoGPresenceRow = TwoGPresenceRow(
            plmn = record.plmn,
            placeKey = record.placeKey,
            daysSeen = record.daysSeen.coerceAtLeast(0),
            firstDay = record.firstDay,
            lastDay = record.lastDay,
            sibGeranSeen = record.sibGeranSeen,
            lastIncidentMs = record.lastIncidentMs,
        )
    }
}

/**
 * The phone's own position for the 2G place key: the newest location fix of the recorder, and
 * Settings, Your data, Use location. A failed read throws.
 *
 * A fix with a latitude or longitude that is not a number or out of range is not a position: it
 * gives null, so there is no place key and nothing is learned.
 */
class StoreOwnPositionSource @Inject constructor(
    private val dao: LocationDao,
    private val preferences: PreferenceStore,
) : OwnPositionSource {
    override suspend fun locationUseOn(): Boolean = preferences.get(LocationPrefs.USE_LOCATION).first()

    override suspend fun latestFix(): OwnFix? = dao.latestFix()?.let(::toFix)

    internal companion object {
        fun toFix(row: LocationFixRow): OwnFix? {
            val valid = row.tsMs >= 0L &&
                row.lat.isFinite() && row.lat in -90.0..90.0 &&
                row.lon.isFinite() && row.lon in -180.0..180.0
            return if (valid) OwnFix(tsMs = row.tsMs, lat = row.lat, lon = row.lon) else null
        }
    }
}
