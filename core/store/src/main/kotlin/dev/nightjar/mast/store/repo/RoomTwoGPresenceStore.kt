package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.store.TwoGPresenceStore
import dev.nightjar.mast.store.api.TwoGPresenceDao
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The learned 2G presence per network and place, over the `two_g_presence` table of the encrypted
 * store.
 *
 * Day counting: the table keeps the first day, the last day and the count, not each day. A day
 * before the first day or after the last day counts as a new day. A day from the first day to the
 * last day counts as already seen. Days come in order in normal use, so the count is exact; a day
 * that arrives late and falls inside the range is not counted. The count can only be too low, so 2G
 * becomes normal at a place later, never earlier.
 *
 * Ordering: [forPlace] gives the records by network.
 *
 * A row that cannot be read back as a [TwoGPresenceRecord] (an empty key, a negative count or a
 * first day after the last day) reads as no record, so 2G at that place is not normal.
 */
@Singleton
class RoomTwoGPresenceStore internal constructor(
    private val db: RoomDatabase,
    private val records: TwoGPresenceDao,
) : TwoGPresenceStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.twoGPresenceDao())

    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord? =
        records.get(plmn, placeKey)?.toRecord()

    override suspend fun forPlace(placeKey: String): List<TwoGPresenceRecord> = db.withTransaction {
        plmnsAt(placeKey).mapNotNull { plmn -> records.get(plmn, placeKey)?.toRecord() }
    }

    /**
     * @throws IllegalArgumentException when [day] is before the epoch, or [plmn] or [placeKey] is
     *   empty.
     */
    override suspend fun markDay(plmn: String, placeKey: String, day: Long, sibGeranSeen: Boolean): TwoGPresenceRecord {
        require(day >= 0) { "A day cannot be before the epoch: $day" }
        return db.withTransaction {
            val old = records.get(plmn, placeKey)
            val range = old?.countedRange()
            val oldDays = old?.daysSeen ?: 0
            // Build the record first: its checks may refuse the values, and then nothing changes.
            val next = TwoGPresenceRecord(
                plmn = plmn,
                placeKey = placeKey,
                // A row with no counted day or a broken range starts again from this day.
                daysSeen = when {
                    range == null -> 1
                    day in range -> oldDays
                    else -> oldDays.saturatingIncrement()
                },
                firstDay = if (range == null) day else minOf(range.first, day),
                lastDay = if (range == null) day else maxOf(range.last, day),
                sibGeranSeen = (old?.sibGeranSeen ?: false) || sibGeranSeen,
                lastIncidentMs = old?.lastIncidentMs,
            )
            records.upsert(next.toRow())
            next
        }
    }

    override suspend fun markIncident(plmn: String, placeKey: String, atMs: Long) {
        db.withTransaction {
            val old = records.get(plmn, placeKey) ?: return@withTransaction
            records.upsert(old.copy(lastIncidentMs = atMs))
        }
    }

    /** The networks that have a record at [placeKey], in order. */
    private fun plmnsAt(placeKey: String): List<String> =
        db.openHelper.writableDatabase.query(PLMNS_AT_PLACE, arrayOf<Any?>(placeKey)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    if (!cursor.isNull(0)) add(cursor.getString(0))
                }
            }
        }

    /** The days already counted, or null when the row has none or its range is broken. */
    private fun TwoGPresenceRow.countedRange(): LongRange? {
        val first = firstDay ?: return null
        val last = lastDay ?: return null
        return if (daysSeen > 0 && first <= last) first..last else null
    }

    private fun TwoGPresenceRow.toRecord(): TwoGPresenceRecord? = try {
        TwoGPresenceRecord(
            plmn = plmn,
            placeKey = placeKey,
            daysSeen = daysSeen,
            firstDay = firstDay,
            lastDay = lastDay,
            sibGeranSeen = sibGeranSeen,
            lastIncidentMs = lastIncidentMs,
        )
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun TwoGPresenceRecord.toRow(): TwoGPresenceRow = TwoGPresenceRow(
        plmn = plmn,
        placeKey = placeKey,
        daysSeen = daysSeen,
        firstDay = firstDay,
        lastDay = lastDay,
        sibGeranSeen = sibGeranSeen,
        lastIncidentMs = lastIncidentMs,
    )

    private fun Int.saturatingIncrement(): Int = if (this == Int.MAX_VALUE) this else this + 1

    private companion object {
        const val PLMNS_AT_PLACE: String = "SELECT plmn FROM two_g_presence WHERE place_key = ? ORDER BY plmn"
    }
}
