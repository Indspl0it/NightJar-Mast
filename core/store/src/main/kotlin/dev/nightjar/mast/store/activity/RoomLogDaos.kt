package dev.nightjar.mast.store.activity

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.MuteDao
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationLogDao
import dev.nightjar.mast.store.api.NotificationRow
import dev.nightjar.mast.store.api.WipeLogRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [NotificationLogDao] for `notifications`.
 *
 * The abstract members are the SQL. Consumers use the [NotificationLogDao] functions only.
 */
@Dao
abstract class RoomNotificationLogDao : NotificationLogDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: NotificationEntity): Long

    @Query("UPDATE notifications SET delivered_ms = :deliveredMs WHERE id = :id")
    abstract suspend fun setDelivered(id: Long, deliveredMs: Long): Int

    @Query(
        """
        SELECT COUNT(*) FROM notifications
        WHERE kind = :kind AND ts_ms >= :sinceMs AND (:simId IS NULL OR sim_id = :simId)
        """,
    )
    abstract override suspend fun countSince(kind: String, sinceMs: Long, simId: Long?): Int

    @Query("SELECT * FROM notifications WHERE incident_id = :incidentId ORDER BY ts_ms, id")
    abstract suspend fun entitiesForIncident(incidentId: Long): List<NotificationEntity>

    @Query("SELECT * FROM notifications WHERE digest_id = :digestId ORDER BY ts_ms, id")
    abstract suspend fun entitiesForDigest(digestId: Long): List<NotificationEntity>

    @Query("SELECT * FROM notifications WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun entitiesBetween(fromMs: Long, toMs: Long): List<NotificationEntity>

    override suspend fun insert(row: NotificationRow): Long = insertEntity(row.toEntity())

    override suspend fun markDelivered(id: Long, deliveredMs: Long): Boolean = setDelivered(id, deliveredMs) > 0

    override suspend fun forIncident(incidentId: Long): List<NotificationRow> =
        entitiesForIncident(incidentId).map { it.toRow() }

    override suspend fun forDigest(digestId: Long): List<NotificationRow> =
        entitiesForDigest(digestId).map { it.toRow() }

    override suspend fun between(fromMs: Long, toMs: Long): List<NotificationRow> =
        entitiesBetween(fromMs, toMs).map { it.toRow() }

    @Query(
        """
        SELECT * FROM notifications
        WHERE kind = 'suppressed' AND suppressed_reason = 'frequency'
            AND digest_id IS NULL AND delivered_ms IS NULL
        ORDER BY ts_ms, id
        LIMIT :limit
        """,
    )
    abstract suspend fun heldEntities(limit: Int): List<NotificationEntity>

    @Query("UPDATE notifications SET digest_id = :digestId WHERE id IN (:ids)")
    abstract suspend fun setDigest(digestId: Long, ids: List<Long>): Int

    override suspend fun heldForDigest(limit: Int): List<NotificationRow> {
        require(limit >= 1) { "The limit is 1 or more: $limit" }
        return heldEntities(limit).map { it.toRow() }
    }

    @Transaction
    override suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long {
        val digestId = insertEntity(
            NotificationRow(tsMs = atMs, kind = KIND_DIGEST, deliveredMs = if (delivered) atMs else null).toEntity(),
        )
        // The digest row carries its own ID, so a digest with no item is still one group.
        val ids = (rowIds + digestId).distinct()
        // Stay below the SQLite limit of bound variables in one statement.
        ids.chunked(MAX_IDS_PER_UPDATE).forEach { setDigest(digestId, it) }
        return digestId
    }

    private companion object {
        const val KIND_DIGEST = "digest"
        const val MAX_IDS_PER_UPDATE = 500
    }
}

/** Room implementation of [MuteDao] for `mutes`. */
@Dao
abstract class RoomMuteDao : MuteDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: MuteEntity): Long

    @Query("UPDATE mutes SET unmuted_ms = :unmutedMs WHERE id = :id")
    abstract suspend fun setUnmuted(id: Long, unmutedMs: Long): Int

    /** Same rule as [MuteRow.activeAt]. */
    @Query(
        """
        SELECT * FROM mutes
        WHERE muted_ms <= :nowMs AND unmuted_ms IS NULL AND (until_ms IS NULL OR :nowMs < until_ms)
        ORDER BY muted_ms, id
        """,
    )
    abstract suspend fun activeEntitiesAt(nowMs: Long): List<MuteEntity>

    @Query("SELECT * FROM mutes ORDER BY muted_ms DESC, id DESC")
    abstract fun observeEntities(): Flow<List<MuteEntity>>

    override suspend fun insert(row: MuteRow): Long = insertEntity(row.toEntity())

    override suspend fun unmute(id: Long, unmutedMs: Long): Boolean = setUnmuted(id, unmutedMs) > 0

    override suspend fun activeAt(nowMs: Long): List<MuteRow> = activeEntitiesAt(nowMs).map { it.toRow() }

    override fun observeAll(): Flow<List<MuteRow>> = observeEntities().map { list -> list.map { it.toRow() } }
}

/** Room implementation of [ExportLogDao] for `exports` and `wipe_log`. */
@Dao
abstract class RoomExportLogDao : ExportLogDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertExportEntity(entity: ExportEntity): Long

    @Query("SELECT * FROM exports ORDER BY ts_ms DESC, id DESC")
    abstract fun observeExportEntities(): Flow<List<ExportEntity>>

    @Query("UPDATE exports SET file_sha256 = :fileSha256, size_bytes = :sizeBytes WHERE id = :id")
    abstract override suspend fun updateExportFile(id: Long, fileSha256: String, sizeBytes: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertWipeEntity(entity: WipeLogEntity): Long

    @Query("SELECT * FROM wipe_log ORDER BY ts_ms DESC, id DESC")
    abstract suspend fun wipeEntities(): List<WipeLogEntity>

    override suspend fun insertExport(row: ExportRow): Long = insertExportEntity(row.toEntity())

    override fun observeExports(): Flow<List<ExportRow>> =
        observeExportEntities().map { list -> list.map { it.toRow() } }

    override suspend fun insertWipe(row: WipeLogRow): Long = insertWipeEntity(row.toEntity())

    override suspend fun wipes(): List<WipeLogRow> = wipeEntities().map { it.toRow() }
}
