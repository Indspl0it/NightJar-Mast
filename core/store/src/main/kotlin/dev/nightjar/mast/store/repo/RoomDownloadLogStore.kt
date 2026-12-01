package dev.nightjar.mast.store.repo

import androidx.room.RoomDatabase
import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.store.DownloadLogStore
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The log of every download request over the `downloads` table of the encrypted store.
 *
 * Ordering: [observe] gives the newest entry first, by time and then by ID.
 *
 * A row that cannot be read back as a [DownloadLogEntry] (an empty host or a negative byte count)
 * is left out of the list, so one bad row never stops the log from showing.
 */
@Singleton
class RoomDownloadLogStore internal constructor(
    private val db: RoomDatabase,
    private val downloads: DownloadLogDao,
) : DownloadLogStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.downloadLogDao())

    override suspend fun append(entry: DownloadLogEntry): Long = downloads.insert(
        DownloadRow(
            tsMs = entry.tsMs,
            jobId = entry.jobId,
            purpose = entry.purpose,
            host = entry.host,
            path = entry.path,
            method = entry.method,
            bytesIn = entry.bytesIn,
            bytesOut = entry.bytesOut,
            status = entry.status,
            durationMs = entry.durationMs,
            regionBox = entry.regionBox,
            blockedReason = entry.blockedReason,
        ),
    )

    /** @throws IllegalArgumentException when [limit] is less than 1. */
    override fun observe(limit: Int): Flow<List<DownloadLogEntry>> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return downloads.observeRecent(limit).map { rows -> rows.mapNotNull { it.toEntry() } }
    }

    override suspend fun purgeBefore(cutoffMs: Long): Int = db.withTransaction {
        db.openHelper.writableDatabase.compileStatement(DELETE_BEFORE).use { statement ->
            statement.bindLong(1, cutoffMs)
            statement.executeUpdateDelete()
        }
    }

    private fun DownloadRow.toEntry(): DownloadLogEntry? = try {
        DownloadLogEntry(
            id = id,
            tsMs = tsMs,
            jobId = jobId,
            purpose = purpose,
            host = host,
            path = path,
            method = method,
            bytesIn = bytesIn,
            bytesOut = bytesOut,
            status = status,
            durationMs = durationMs,
            regionBox = regionBox,
            blockedReason = blockedReason,
        )
    } catch (e: IllegalArgumentException) {
        null
    }

    private companion object {
        const val DELETE_BEFORE: String = "DELETE FROM downloads WHERE ts_ms < ?"
    }
}
