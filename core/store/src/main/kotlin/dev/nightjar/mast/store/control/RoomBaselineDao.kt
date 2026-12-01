package dev.nightjar.mast.store.control

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import dev.nightjar.mast.store.api.BaselineBinDao
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.SimLastUpdate

/**
 * Room implementation of [BaselineDao] and [BaselineBinDao] for `baselines`.
 *
 * The abstract members are the SQL. Consumers use the [BaselineDao] and [BaselineBinDao] functions
 * only.
 */
@Dao
abstract class RoomBaselineDao : BaselineDao, BaselineBinDao {

    /**
     * Returns -1 when a row with the same unique key exists. A missing SIM still fails: SQLite
     * never applies the conflict clause to foreign-key constraints.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertOrIgnore(entity: BaselineEntity): Long

    /** Updates the value columns of the row with the unique key. The id stays the same. */
    @Query(
        "UPDATE baselines SET stats = :stats, learning_state = :learningState, " +
            "learning_days = :learningDays, updated_ms = :updatedMs " +
            "WHERE sim_id = :simId AND plmn = :plmn AND metric = :metric AND area_key = :areaKey AND bin = :bin",
    )
    abstract suspend fun updateByKey(
        simId: Long,
        plmn: String,
        metric: String,
        areaKey: String,
        bin: Int,
        stats: ByteArray,
        learningState: String,
        learningDays: Int,
        updatedMs: Long,
    ): Int

    @Query(
        "SELECT id FROM baselines WHERE sim_id = :simId AND plmn = :plmn AND metric = :metric " +
            "AND area_key = :areaKey AND bin = :bin",
    )
    abstract suspend fun idForKey(simId: Long, plmn: String, metric: String, areaKey: String, bin: Int): Long?

    @Query(
        "SELECT * FROM baselines WHERE sim_id = :simId AND plmn = :plmn AND metric = :metric " +
            "AND area_key = :areaKey AND bin = :bin",
    )
    abstract suspend fun entityForKey(
        simId: Long,
        plmn: String,
        metric: String,
        areaKey: String,
        bin: Int,
    ): BaselineEntity?

    @Query("SELECT * FROM baselines WHERE sim_id = :simId AND plmn = :plmn ORDER BY metric, area_key, bin")
    abstract suspend fun entitiesForSim(simId: Long, plmn: String): List<BaselineEntity>

    @Query("SELECT * FROM baselines WHERE sim_id = :simId ORDER BY plmn, metric, area_key, bin")
    abstract suspend fun entitiesForSimAllNetworks(simId: Long): List<BaselineEntity>

    @Query("SELECT id FROM sims WHERE iccid_hash = :iccidHash")
    abstract override suspend fun simIdForHash(iccidHash: String): Long?

    @Query("DELETE FROM baselines WHERE sim_id = :simId")
    abstract override suspend fun deleteForSim(simId: Long): Int

    @Query(
        "SELECT b.sim_id AS simId, s.iccid_hash AS iccidHash, MAX(b.updated_ms) AS updatedMs " +
            "FROM baselines b JOIN sims s ON s.id = b.sim_id GROUP BY b.sim_id, s.iccid_hash",
    )
    abstract override suspend fun lastUpdates(): List<SimLastUpdate>

    /**
     * Keys on the unique index (simId, plmn, metric, areaKey, bin), never on [BaselineRow.id].
     * The insert is ignored when the key exists; then the row with that key is updated in place,
     * so its id stays the same. An insert with REPLACE would delete the old row and give a new id.
     */
    @Transaction
    override suspend fun upsert(row: BaselineRow): Long {
        val inserted = insertOrIgnore(row.copy(id = 0).toEntity())
        if (inserted != -1L) return inserted
        updateByKey(
            simId = row.simId,
            plmn = row.plmn,
            metric = row.metric,
            areaKey = row.areaKey,
            bin = row.bin,
            stats = row.stats.toByteArray(),
            learningState = row.learningState,
            learningDays = row.learningDays,
            updatedMs = row.updatedMs,
        )
        return checkNotNull(idForKey(row.simId, row.plmn, row.metric, row.areaKey, row.bin)) {
            "baseline row vanished inside its upsert transaction"
        }
    }

    override suspend fun get(simId: Long, plmn: String, metric: String, areaKey: String, bin: Int): BaselineRow? =
        entityForKey(simId, plmn, metric, areaKey, bin)?.toRow()

    override suspend fun forSim(simId: Long, plmn: String): List<BaselineRow> =
        entitiesForSim(simId, plmn).map { it.toRow() }

    @Transaction
    override suspend fun upsertAll(rows: List<BaselineRow>) {
        for (row in rows) upsert(row)
    }

    override suspend fun forSimAllNetworks(simId: Long): List<BaselineRow> =
        entitiesForSimAllNetworks(simId).map { it.toRow() }
}
