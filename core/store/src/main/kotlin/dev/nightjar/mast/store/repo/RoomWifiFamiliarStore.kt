package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.WifiFamiliarRecord
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import dev.nightjar.mast.store.api.WifiFamiliarDao
import dev.nightjar.mast.store.api.WifiFamiliarRow
import dev.nightjar.mast.store.db.NightJarDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The Wi-Fi access points the phone used, over the `wifi_familiar` table of the encrypted store.
 *
 * Day counting: the table keeps the first day, the last day and the count, not each day. A day
 * before the first day or after the last day counts as a new day. A day from the first day to the
 * last day counts as already seen. Days come in order in normal use, so the count is exact; a day
 * that arrives late and falls inside the range is not counted. The count can only be too low, so a
 * network becomes familiar later, never earlier. The newest SSID hash replaces the stored one.
 *
 * A row that cannot be read back as a [WifiFamiliarRecord] (an empty BSSID hash, a negative count
 * or a first day after the last day) reads as no record, so the network is not familiar.
 */
@Singleton
class RoomWifiFamiliarStore internal constructor(
    private val db: RoomDatabase,
    private val records: WifiFamiliarDao,
) : WifiFamiliarStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.wifiFamiliarDao())

    override suspend fun get(bssidHash: String): WifiFamiliarRecord? = records.get(bssidHash)?.toRecord()

    /** @throws IllegalArgumentException when [day] is before the epoch or [bssidHash] is empty. */
    override suspend fun markDay(bssidHash: String, ssidHash: String, day: Long): WifiFamiliarRecord {
        require(day >= 0) { "A day cannot be before the epoch: $day" }
        return db.withTransaction {
            // A row with no counted day or a broken range starts again from this day.
            val old = records.get(bssidHash)?.takeIf { it.daysSeen > 0 && it.firstDay <= it.lastDay }
            // Build the record first: its checks may refuse the values, and then nothing changes.
            val next = if (old == null) {
                WifiFamiliarRecord(
                    bssidHash = bssidHash,
                    ssidHash = ssidHash,
                    daysSeen = 1,
                    firstDay = day,
                    lastDay = day,
                )
            } else {
                WifiFamiliarRecord(
                    bssidHash = bssidHash,
                    ssidHash = ssidHash,
                    daysSeen = if (day in old.firstDay..old.lastDay) {
                        old.daysSeen
                    } else {
                        old.daysSeen.saturatingIncrement()
                    },
                    firstDay = minOf(old.firstDay, day),
                    lastDay = maxOf(old.lastDay, day),
                )
            }
            records.upsert(
                WifiFamiliarRow(
                    bssidHash = next.bssidHash,
                    ssidHash = next.ssidHash,
                    daysSeen = next.daysSeen,
                    firstDay = next.firstDay,
                    lastDay = next.lastDay,
                ),
            )
            next
        }
    }

    override suspend fun purgeUnseenSince(day: Long): Int = db.withTransaction {
        db.openHelper.writableDatabase.compileStatement(DELETE_UNSEEN_SINCE).use { statement ->
            statement.bindLong(1, day)
            statement.executeUpdateDelete()
        }
    }

    private fun WifiFamiliarRow.toRecord(): WifiFamiliarRecord? = try {
        WifiFamiliarRecord(
            bssidHash = bssidHash,
            ssidHash = ssidHash,
            daysSeen = daysSeen,
            firstDay = firstDay,
            lastDay = lastDay,
        )
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun Int.saturatingIncrement(): Int = if (this == Int.MAX_VALUE) this else this + 1

    private companion object {
        const val DELETE_UNSEEN_SINCE: String = "DELETE FROM wifi_familiar WHERE last_day < ?"
    }
}
