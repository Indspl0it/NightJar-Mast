package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** Learned baselines. */
interface BaselineDao {
    /** Inserts the row, or replaces the row with the same (simId, plmn, metric, areaKey, bin). */
    suspend fun upsert(row: BaselineRow): Long

    suspend fun get(simId: Long, plmn: String, metric: String, areaKey: String = "", bin: Int): BaselineRow?

    /** Baselines of one SIM on one network, ordered by metric, area key and bin. */
    suspend fun forSim(simId: Long, plmn: String): List<BaselineRow>
}

/**
 * The latest baseline change of one SIM.
 *
 * @property simId The `sims` row ID.
 * @property iccidHash The hashed ICCID of that SIM.
 * @property updatedMs The latest `updated_ms` of its baseline rows.
 */
data class SimLastUpdate(val simId: Long, val iccidHash: String, val updatedMs: Long)

/** The per-SIM baseline queries that the baseline engine needs to save and restore its bins. */
interface BaselineBinDao {
    /** The `sims` row ID of the SIM with [iccidHash], or null when there is no such row. */
    suspend fun simIdForHash(iccidHash: String): Long?

    /** Inserts or replaces every row, as [BaselineDao.upsert] does, in one transaction. */
    suspend fun upsertAll(rows: List<BaselineRow>)

    /** Every baseline of one SIM, on all networks, ordered by network, metric, area key and bin. */
    suspend fun forSimAllNetworks(simId: Long): List<BaselineRow>

    /** Deletes every baseline of one SIM. Returns the number deleted. */
    suspend fun deleteForSim(simId: Long): Int

    /** The latest change of each SIM that has baselines. */
    suspend fun lastUpdates(): List<SimLastUpdate>
}

/** Analyzer checkpoints. */
interface AnalyzerStateDao {
    /** Inserts the row, or replaces the row with the same (analyzerId, simId). */
    suspend fun upsert(row: AnalyzerStateRow)

    suspend fun get(analyzerId: String, simId: Long): AnalyzerStateRow?

    /** Rows of the analyzer, ordered by sim id. */
    suspend fun forAnalyzer(analyzerId: String): List<AnalyzerStateRow>

    /** Returns false when no such row exists. */
    suspend fun delete(analyzerId: String, simId: Long): Boolean
}

/** Long-lived analyzer history. */
interface AnalyzerHistoryDao {
    /**
     * Inserts each row, or replaces the row with the same (simSlot, analyzerId), all in one
     * transaction. Throws [IllegalArgumentException], and writes nothing, when a payload is larger
     * than [AnalyzerHistoryRow.MAX_PAYLOAD_BYTES].
     */
    suspend fun upsertAll(rows: List<AnalyzerHistoryRow>)

    /** The rows of the slot whose payload is within the size limit, ordered by analyzer ID. */
    suspend fun forSlot(simSlot: Long): List<AnalyzerHistoryRow>

    /** Deletes the rows of the slot whose payload is over the size limit. Returns how many. */
    suspend fun deleteOversized(simSlot: Long): Int

    /** Returns false when no such row exists. */
    suspend fun delete(analyzerId: String, simSlot: Long): Boolean
}

/** Protection level, overrides, triggers and the computed desired state. */
interface PolicyDao {
    /** Inserts the row, or replaces the row with the same sim id. */
    suspend fun upsertState(row: PolicyStateRow)

    suspend fun state(simId: Long): PolicyStateRow?

    /** All policy states, ordered by sim id. */
    fun observeStates(): Flow<List<PolicyStateRow>>

    /** Inserts the override, or replaces the row with the same (simId, featureId). */
    suspend fun upsertOverride(row: PolicyOverrideRow)

    /** Returns false when no such override exists. */
    suspend fun deleteOverride(simId: Long, featureId: String): Boolean

    /** All overrides, ordered by sim id, then feature id. */
    fun observeOverrides(): Flow<List<PolicyOverrideRow>>

    suspend fun insertTrigger(row: PolicyTriggerRow): Long

    /** Replaces the trigger with the same id. Returns false when no such trigger exists. */
    suspend fun updateTrigger(row: PolicyTriggerRow): Boolean

    /** Returns false when no such trigger exists. */
    suspend fun deleteTrigger(id: Long): Boolean

    /** All triggers, ordered by id. */
    fun observeTriggers(): Flow<List<PolicyTriggerRow>>

    /** Replaces every desired-state row of the SIM with [rows] in one step. */
    suspend fun replaceDesiredState(simId: Long, rows: List<DesiredStateRow>)

    /** Desired state of the SIM, ordered by feature id. */
    suspend fun desiredState(simId: Long): List<DesiredStateRow>

    fun observeDesiredState(simId: Long): Flow<List<DesiredStateRow>>
}

/** The enforcement write-ahead journal. */
interface JournalDao {
    /**
     * Records a new transaction. An existing txn id throws [IllegalArgumentException]. So does a row
     * that fails [requireValid]: a txn id or revert id that is not canonical `TxnId.toText` text, or an
     * unknown state key.
     */
    suspend fun begin(row: JournalRow)

    /**
     * Replaces the transaction with the same txn id. Returns false when no such transaction exists.
     * A row that fails [requireValid] throws [IllegalArgumentException], also when the transaction is unknown.
     */
    suspend fun update(row: JournalRow): Boolean

    suspend fun get(txnId: String): JournalRow?

    /** Transactions still in state begun, oldest first. Start-up resolves these. */
    suspend fun unresolved(): List<JournalRow>

    /** Transactions of the feature, newest first. */
    suspend fun byFeature(featureId: String): List<JournalRow>

    /** The newest [limit] transactions, newest first. */
    fun observeRecent(limit: Int): Flow<List<JournalRow>>

    /**
     * Transactions with `begunMs` in `[fromMs, toMs)`, oldest first, at most [limit]. All states.
     * The default reads the recent rows; a database answers it in SQL.
     */
    suspend fun begunBetween(fromMs: Long, toMs: Long, limit: Int): List<JournalRow> {
        if (limit <= 0) return emptyList()
        return observeRecent(Int.MAX_VALUE).first()
            .filter { it.begunMs >= fromMs && it.begunMs < toMs }
            .sortedWith(compareBy({ it.begunMs }, { it.txnId.length }, { it.txnId }))
            .take(limit)
    }
}

/** Partition backups. */
interface BackupDao {
    suspend fun insert(row: BackupRow): Long

    /** The newest backup of the partition, or null. */
    suspend fun latest(partition: String): BackupRow?

    /** All backups, newest first. */
    fun observeAll(): Flow<List<BackupRow>>

    /** Returns false when no such backup exists. */
    suspend fun markVerified(id: Long, verifiedMs: Long): Boolean

    /** Returns false when no such backup exists. */
    suspend fun markExported(id: Long, exportedMs: Long): Boolean
}
