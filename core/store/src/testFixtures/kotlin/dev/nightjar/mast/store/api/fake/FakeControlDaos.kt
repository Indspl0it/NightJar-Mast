package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.requireValid
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.BackupDao
import dev.nightjar.mast.store.api.BackupRow
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.store.api.PolicyDao
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow
import kotlinx.coroutines.flow.Flow

/** In-memory [BaselineDao]. */
class FakeBaselineDao(private val db: FakeDatabase = FakeDatabase()) : BaselineDao {
    private fun BaselineRow.sameKey(o: BaselineRow) =
        simId == o.simId && plmn == o.plmn && metric == o.metric && areaKey == o.areaKey && bin == o.bin

    override suspend fun upsert(row: BaselineRow): Long = db.write {
        checkSim(row.simId, "baselines")
        val existing = baselines.values().firstOrNull { it.sameKey(row) }
        if (existing != null) {
            baselines.replace(row.copy(id = existing.id))
            existing.id
        } else {
            baselines.insert(row)
        }
    }

    override suspend fun get(simId: Long, plmn: String, metric: String, areaKey: String, bin: Int): BaselineRow? =
        db.read {
            baselines.values().firstOrNull {
                it.simId == simId && it.plmn == plmn && it.metric == metric && it.areaKey == areaKey && it.bin == bin
            }
        }

    override suspend fun forSim(simId: Long, plmn: String): List<BaselineRow> = db.read {
        baselines.values().filter { it.simId == simId && it.plmn == plmn }
            .sortedWith(compareBy({ it.metric }, { it.areaKey }, { it.bin }))
    }
}

/** In-memory [AnalyzerStateDao]. */
class FakeAnalyzerStateDao(private val db: FakeDatabase = FakeDatabase()) : AnalyzerStateDao {
    override suspend fun upsert(row: AnalyzerStateRow) = db.write { analyzerState.put(row) }

    override suspend fun get(analyzerId: String, simId: Long): AnalyzerStateRow? =
        db.read { analyzerState[analyzerId to simId] }

    override suspend fun forAnalyzer(analyzerId: String): List<AnalyzerStateRow> =
        db.read { analyzerState.values().filter { it.analyzerId == analyzerId }.sortedBy { it.simId } }

    override suspend fun delete(analyzerId: String, simId: Long): Boolean =
        db.write { analyzerState.delete(analyzerId to simId) }
}

/** In-memory [AnalyzerHistoryDao]. It refuses an oversized payload like the Room one. */
class FakeAnalyzerHistoryDao(private val db: FakeDatabase = FakeDatabase()) : AnalyzerHistoryDao {
    override suspend fun upsertAll(rows: List<AnalyzerHistoryRow>) {
        for (row in rows) {
            require(row.payload.size <= AnalyzerHistoryRow.MAX_PAYLOAD_BYTES) {
                "History of ${row.analyzerId} is too large: ${row.payload.size} bytes"
            }
        }
        db.write { rows.forEach { analyzerHistory.put(it) } }
    }

    override suspend fun forSlot(simSlot: Long): List<AnalyzerHistoryRow> = db.read {
        analyzerHistory.values()
            .filter { it.simSlot == simSlot && it.payload.size <= AnalyzerHistoryRow.MAX_PAYLOAD_BYTES }
            .sortedBy { it.analyzerId }
    }

    override suspend fun deleteOversized(simSlot: Long): Int = db.write {
        val oversized = analyzerHistory.values()
            .filter { it.simSlot == simSlot && it.payload.size > AnalyzerHistoryRow.MAX_PAYLOAD_BYTES }
        oversized.forEach { analyzerHistory.delete(it.analyzerId to it.simSlot) }
        oversized.size
    }

    override suspend fun delete(analyzerId: String, simSlot: Long): Boolean =
        db.write { analyzerHistory.delete(analyzerId to simSlot) }
}

/** In-memory [PolicyDao]. */
class FakePolicyDao(private val db: FakeDatabase = FakeDatabase()) : PolicyDao {
    override suspend fun upsertState(row: PolicyStateRow) = db.write { policyState.put(row) }

    override suspend fun state(simId: Long): PolicyStateRow? = db.read { policyState[simId] }

    override fun observeStates(): Flow<List<PolicyStateRow>> = db.observe { policyState.values().sortedBy { it.simId } }

    override suspend fun upsertOverride(row: PolicyOverrideRow) = db.write { policyOverrides.put(row) }

    override suspend fun deleteOverride(simId: Long, featureId: String): Boolean =
        db.write { policyOverrides.delete(simId to featureId) }

    override fun observeOverrides(): Flow<List<PolicyOverrideRow>> =
        db.observe { policyOverrides.values().sortedWith(compareBy({ it.simId }, { it.featureId })) }

    override suspend fun insertTrigger(row: PolicyTriggerRow): Long = db.write { policyTriggers.insert(row) }

    override suspend fun updateTrigger(row: PolicyTriggerRow): Boolean = db.write { policyTriggers.replace(row) }

    override suspend fun deleteTrigger(id: Long): Boolean = db.write { policyTriggers.delete(id) }

    override fun observeTriggers(): Flow<List<PolicyTriggerRow>> = db.observe { policyTriggers.values() }

    override suspend fun replaceDesiredState(simId: Long, rows: List<DesiredStateRow>) = db.write {
        constraint(rows.all { it.simId == simId }) { "desired_state rows must all have sim id $simId" }
        desiredState.deleteWhere { it.simId == simId }
        rows.forEach { desiredState.put(it) }
    }

    override suspend fun desiredState(simId: Long): List<DesiredStateRow> =
        db.read { desiredStateOf(simId) }

    override fun observeDesiredState(simId: Long): Flow<List<DesiredStateRow>> = db.observe { desiredStateOf(simId) }

    private fun Tables.desiredStateOf(simId: Long) = desiredState.values().filter { it.simId == simId }.sortedBy { it.featureId }
}

/** In-memory [JournalDao]. */
class FakeJournalDao(private val db: FakeDatabase = FakeDatabase()) : JournalDao {
    private val newestFirst = compareBy<JournalRow>({ it.begunMs }, { it.txnId.length }, { it.txnId }).reversed()

    override suspend fun begin(row: JournalRow) {
        row.requireValid()
        beginChecked(row)
    }

    private suspend fun beginChecked(row: JournalRow) = db.write {
        checkJournal(row.revertOfTxn, "journal")
        constraint(journal.putIfAbsent(row)) { "journal txn ${row.txnId} exists" }
    }

    override suspend fun update(row: JournalRow): Boolean {
        row.requireValid()
        return updateChecked(row)
    }

    private suspend fun updateChecked(row: JournalRow): Boolean = db.write {
        if (row.txnId !in journal) return@write false
        checkJournal(row.revertOfTxn, "journal")
        journal.put(row)
        true
    }

    override suspend fun get(txnId: String): JournalRow? = db.read { journal[txnId] }

    override suspend fun unresolved(): List<JournalRow> = db.read {
        journal.values().filter { it.state == JournalState.BEGUN.key }.sortedWith(compareBy({ it.begunMs }, { it.txnId.length }, { it.txnId }))
    }

    override suspend fun byFeature(featureId: String): List<JournalRow> =
        db.read { journal.values().filter { it.featureId == featureId }.sortedWith(newestFirst) }

    override fun observeRecent(limit: Int): Flow<List<JournalRow>> =
        db.observe { journal.values().sortedWith(newestFirst).take(limit) }
}

/** In-memory [BackupDao]. */
class FakeBackupDao(private val db: FakeDatabase = FakeDatabase()) : BackupDao {
    private val newestFirst = compareBy<BackupRow>({ it.tsMs }, { it.id }).reversed()

    override suspend fun insert(row: BackupRow): Long = db.write { backups.insert(row) }

    override suspend fun latest(partition: String): BackupRow? =
        db.read { backups.values().filter { it.partition == partition }.sortedWith(newestFirst).firstOrNull() }

    override fun observeAll(): Flow<List<BackupRow>> = db.observe { backups.values().sortedWith(newestFirst) }

    override suspend fun markVerified(id: Long, verifiedMs: Long): Boolean =
        db.write { backups.update(id) { it.copy(verifiedMs = verifiedMs) } }

    override suspend fun markExported(id: Long, exportedMs: Long): Boolean =
        db.write { backups.update(id) { it.copy(exportedMs = exportedMs) } }
}
