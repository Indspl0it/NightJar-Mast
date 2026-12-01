package dev.nightjar.mast.store.control

import dev.nightjar.mast.store.api.requireValid
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.core.api.model.policy.JournalState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [JournalDao] for `journal`, the enforcement write-ahead journal.
 *
 * The abstract members are the SQL. Consumers use the [JournalDao] functions only. A row is never
 * replaced by an insert: a REPLACE would delete the old row and break reverts that point at it.
 */
@Dao
abstract class RoomJournalDao : JournalDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: JournalEntity)

    @Update(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun updateEntity(entity: JournalEntity): Int

    @Query("SELECT EXISTS(SELECT 1 FROM journal WHERE txn_id = :txnId)")
    abstract suspend fun txnExists(txnId: String): Boolean

    @Query("SELECT * FROM journal WHERE txn_id = :txnId")
    abstract suspend fun entity(txnId: String): JournalEntity?

    /** Uses idx_journal_state. */
    @Query("SELECT * FROM journal WHERE state = :state ORDER BY begun_ms, length(txn_id), txn_id")
    abstract suspend fun entitiesInState(state: String): List<JournalEntity>

    /** Uses idx_journal_feature. */
    @Query("SELECT * FROM journal WHERE feature_id = :featureId ORDER BY begun_ms DESC, length(txn_id) DESC, txn_id DESC")
    abstract suspend fun entitiesForFeature(featureId: String): List<JournalEntity>

    @Query("SELECT * FROM journal ORDER BY begun_ms DESC, length(txn_id) DESC, txn_id DESC LIMIT :limit")
    abstract fun observeRecentEntities(limit: Int): Flow<List<JournalEntity>>

    /** A scan of the journal: it is small (one row for each change) and has no index on the begin time. */
    @Query("SELECT * FROM journal WHERE begun_ms >= :fromMs AND begun_ms < :toMs ORDER BY begun_ms, length(txn_id), txn_id LIMIT :limit")
    abstract suspend fun entitiesBegunBetween(fromMs: Long, toMs: Long, limit: Int): List<JournalEntity>

    /**
     * The existence check and the insert run in one transaction. A duplicate txn id throws
     * [IllegalArgumentException], as the interface states, and the journal stays unchanged.
     * An unknown revert target fails on the foreign key.
     */
    @Transaction
    override suspend fun begin(row: JournalRow) {
        row.requireValid()
        require(!txnExists(row.txnId)) { "journal txn ${row.txnId} exists" }
        insertEntity(row.toEntity())
    }

    override suspend fun update(row: JournalRow): Boolean {
        row.requireValid()
        return updateEntity(row.toEntity()) > 0
    }

    override suspend fun get(txnId: String): JournalRow? = entity(txnId)?.toRow()

    /** Transactions still in state begun, oldest first. Start-up resolves these before any new write. */
    override suspend fun unresolved(): List<JournalRow> = entitiesInState(JournalState.BEGUN.key).map { it.toRow() }

    override suspend fun byFeature(featureId: String): List<JournalRow> =
        entitiesForFeature(featureId).map { it.toRow() }

    override suspend fun begunBetween(fromMs: Long, toMs: Long, limit: Int): List<JournalRow> =
        if (limit <= 0) emptyList() else entitiesBegunBetween(fromMs, toMs, limit).map { it.toRow() }

    override fun observeRecent(limit: Int): Flow<List<JournalRow>> =
        observeRecentEntities(limit).map { list -> list.map { it.toRow() } }
}
