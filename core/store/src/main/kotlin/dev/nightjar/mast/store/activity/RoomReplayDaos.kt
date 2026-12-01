package dev.nightjar.mast.store.activity

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.api.ResearchAuditRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room implementation of [ReplayDao] for `replay_runs`.
 *
 * Deleting a run removes its replay findings and its corpus results. The foreign keys of those
 * tables do this with ON DELETE CASCADE, so the delete needs no second statement.
 */
@Dao
abstract class RoomReplayDao : ReplayDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: ReplayRunEntity): Long

    /** Returns the number of rows changed: 1, or 0 when no run has the id. */
    @Update
    abstract suspend fun updateEntity(entity: ReplayRunEntity): Int

    @Query("SELECT * FROM replay_runs WHERE id = :id")
    abstract suspend fun entity(id: Long): ReplayRunEntity?

    @Query("SELECT * FROM replay_runs WHERE id = :id")
    abstract fun observeEntity(id: Long): Flow<ReplayRunEntity?>

    @Query("SELECT * FROM replay_runs WHERE state IN ('queued', 'running') ORDER BY created_ms, id")
    abstract suspend fun unfinishedEntities(): List<ReplayRunEntity>

    @Query("SELECT * FROM replay_runs ORDER BY created_ms DESC, id DESC")
    abstract fun observeEntities(): Flow<List<ReplayRunEntity>>

    @Query("DELETE FROM replay_runs WHERE id = :id")
    abstract suspend fun deleteEntity(id: Long): Int

    override suspend fun insertRun(row: ReplayRunRow): Long = insertEntity(row.toEntity())

    override suspend fun updateRun(row: ReplayRunRow): Boolean = updateEntity(row.toEntity()) > 0

    override suspend fun run(id: Long): ReplayRunRow? = entity(id)?.toRow()

    override fun observeRun(id: Long): Flow<ReplayRunRow?> = observeEntity(id).map { it?.toRow() }

    override suspend fun unfinished(): List<ReplayRunRow> = unfinishedEntities().map { it.toRow() }

    override fun observeRuns(): Flow<List<ReplayRunRow>> = observeEntities().map { list -> list.map { it.toRow() } }

    override suspend fun deleteRun(id: Long): Boolean = deleteEntity(id) > 0
}

/** Room implementation of [CorpusDao] for `corpus_traces` and `corpus_results`. */
@Dao
abstract class RoomCorpusDao : CorpusDao {

    /** Returns -1 when a trace with the same SHA-256 exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertTraceEntity(entity: CorpusTraceEntity): Long

    @Query("SELECT * FROM corpus_traces WHERE sha256 = :sha256")
    abstract suspend fun traceEntityBySha256(sha256: String): CorpusTraceEntity?

    @Query("SELECT * FROM corpus_traces ORDER BY id")
    abstract fun observeTraceEntities(): Flow<List<CorpusTraceEntity>>

    @Query("DELETE FROM corpus_traces WHERE id = :id")
    abstract suspend fun deleteTraceEntity(id: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertResultEntities(entities: List<CorpusResultEntity>)

    @Query("SELECT * FROM corpus_results WHERE run_id = :runId ORDER BY analyzer_id, analyzer_version")
    abstract suspend fun resultEntities(runId: Long): List<CorpusResultEntity>

    override suspend fun insertTrace(row: CorpusTraceRow): Long = insertTraceEntity(row.toEntity())

    override suspend fun traceBySha256(sha256: String): CorpusTraceRow? = traceEntityBySha256(sha256)?.toRow()

    override fun observeTraces(): Flow<List<CorpusTraceRow>> =
        observeTraceEntities().map { list -> list.map { it.toRow() } }

    override suspend fun deleteTrace(id: Long): Boolean = deleteTraceEntity(id) > 0

    override suspend fun upsertResults(rows: List<CorpusResultRow>) = upsertResultEntities(rows.map { it.toEntity() })

    override suspend fun results(runId: Long): List<CorpusResultRow> = resultEntities(runId).map { it.toRow() }
}

/** Room implementation of [ResearchAuditDao] for `research_audit`. */
@Dao
abstract class RoomResearchAuditDao : ResearchAuditDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    abstract suspend fun insertEntity(entity: ResearchAuditEntity): Long

    @Query("SELECT * FROM research_audit WHERE ts_ms >= :fromMs AND ts_ms < :toMs ORDER BY ts_ms, id")
    abstract suspend fun entitiesBetween(fromMs: Long, toMs: Long): List<ResearchAuditEntity>

    @Query("SELECT * FROM research_audit ORDER BY ts_ms DESC, id DESC LIMIT :limit")
    abstract fun observeRecentEntities(limit: Int): Flow<List<ResearchAuditEntity>>

    override suspend fun insert(row: ResearchAuditRow): Long = insertEntity(row.toEntity())

    override suspend fun between(fromMs: Long, toMs: Long): List<ResearchAuditRow> =
        entitiesBetween(fromMs, toMs).map { it.toRow() }

    override fun observeRecent(limit: Int): Flow<List<ResearchAuditRow>> =
        observeRecentEntities(limit).map { list -> list.map { it.toRow() } }
}
