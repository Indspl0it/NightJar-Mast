package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.CorpusDao
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ExportLogDao
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.MuteDao
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationLogDao
import dev.nightjar.mast.store.api.NotificationRow
import dev.nightjar.mast.store.api.ReplayDao
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ReplayState
import dev.nightjar.mast.store.api.ResearchAuditDao
import dev.nightjar.mast.store.api.ResearchAuditRow
import dev.nightjar.mast.store.api.WipeLogRow
import kotlinx.coroutines.flow.Flow

/** In-memory [NotificationLogDao]. */
class FakeNotificationLogDao(private val db: FakeDatabase = FakeDatabase()) : NotificationLogDao {
    private val byTime = compareBy<NotificationRow>({ it.tsMs }, { it.id })

    override suspend fun insert(row: NotificationRow): Long = db.write {
        checkIncident(row.incidentId, "notifications")
        notifications.insert(row)
    }

    override suspend fun markDelivered(id: Long, deliveredMs: Long): Boolean =
        db.write { notifications.update(id) { it.copy(deliveredMs = deliveredMs) } }

    override suspend fun countSince(kind: String, sinceMs: Long, simId: Long?): Int = db.read {
        notifications.values().count { it.kind == kind && it.tsMs >= sinceMs && (simId == null || it.simId == simId) }
    }

    override suspend fun forIncident(incidentId: Long): List<NotificationRow> =
        db.read { notifications.values().filter { it.incidentId == incidentId }.sortedWith(byTime) }

    override suspend fun forDigest(digestId: Long): List<NotificationRow> =
        db.read { notifications.values().filter { it.digestId == digestId }.sortedWith(byTime) }

    override suspend fun between(fromMs: Long, toMs: Long): List<NotificationRow> =
        db.read { notifications.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(byTime) }

    override suspend fun heldForDigest(limit: Int): List<NotificationRow> {
        require(limit >= 1) { "The limit is 1 or more: $limit" }
        return db.read {
            notifications.values()
                .filter { it.kind == "suppressed" && it.suppressedReason == "frequency" && it.digestId == null && it.deliveredMs == null }
                .sortedWith(byTime)
                .take(limit)
        }
    }

    override suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long = db.write {
        val digestId = notifications.insert(
            NotificationRow(tsMs = atMs, kind = "digest", deliveredMs = if (delivered) atMs else null),
        )
        (rowIds + digestId).distinct().forEach { id -> notifications.update(id) { it.copy(digestId = digestId) } }
        digestId
    }
}

/** In-memory [MuteDao]. */
class FakeMuteDao(private val db: FakeDatabase = FakeDatabase()) : MuteDao {
    override suspend fun insert(row: MuteRow): Long = db.write { mutes.insert(row) }

    override suspend fun unmute(id: Long, unmutedMs: Long): Boolean =
        db.write { mutes.update(id) { it.copy(unmutedMs = unmutedMs) } }

    override suspend fun activeAt(nowMs: Long): List<MuteRow> =
        db.read { mutes.values().filter { it.activeAt(nowMs) }.sortedWith(compareBy({ it.mutedMs }, { it.id })) }

    override fun observeAll(): Flow<List<MuteRow>> =
        db.observe { mutes.values().sortedWith(compareBy<MuteRow>({ it.mutedMs }, { it.id }).reversed()) }
}

/** In-memory [ExportLogDao]. */
class FakeExportLogDao(private val db: FakeDatabase = FakeDatabase()) : ExportLogDao {
    override suspend fun insertExport(row: ExportRow): Long = db.write { exports.insert(row) }

    override fun observeExports(): Flow<List<ExportRow>> =
        db.observe { exports.values().sortedWith(compareBy<ExportRow>({ it.tsMs }, { it.id }).reversed()) }

    override suspend fun updateExportFile(id: Long, fileSha256: String, sizeBytes: Long): Int = db.write {
        if (exports.update(id) { it.copy(fileSha256 = fileSha256, sizeBytes = sizeBytes) }) 1 else 0
    }

    override suspend fun insertWipe(row: WipeLogRow): Long = db.write { wipeLog.insert(row) }

    override suspend fun wipes(): List<WipeLogRow> =
        db.read { wipeLog.values().sortedWith(compareBy<WipeLogRow>({ it.tsMs }, { it.id }).reversed()) }
}

/** In-memory [ReplayDao]. */
class FakeReplayDao(private val db: FakeDatabase = FakeDatabase()) : ReplayDao {
    private val newestFirst = compareBy<ReplayRunRow>({ it.createdMs }, { it.id }).reversed()

    override suspend fun insertRun(row: ReplayRunRow): Long = db.write { replayRuns.insert(row) }

    override suspend fun updateRun(row: ReplayRunRow): Boolean = db.write { replayRuns.replace(row) }

    override suspend fun run(id: Long): ReplayRunRow? = db.read { replayRuns[id] }

    override fun observeRun(id: Long): Flow<ReplayRunRow?> = db.observe { replayRuns[id] }

    override suspend fun unfinished(): List<ReplayRunRow> = db.read {
        replayRuns.values().filter { it.state == ReplayState.QUEUED || it.state == ReplayState.RUNNING }
            .sortedWith(compareBy({ it.createdMs }, { it.id }))
    }

    override fun observeRuns(): Flow<List<ReplayRunRow>> = db.observe { replayRuns.values().sortedWith(newestFirst) }

    override suspend fun deleteRun(id: Long): Boolean = db.write {
        if (!replayRuns.delete(id)) return@write false
        deleteFindings { it.replayRunId == id }
        corpusResults.deleteWhere { it.runId == id }
        true
    }
}

/** In-memory [CorpusDao]. */
class FakeCorpusDao(private val db: FakeDatabase = FakeDatabase()) : CorpusDao {
    override suspend fun insertTrace(row: CorpusTraceRow): Long = db.write {
        if (corpusTraces.values().any { it.sha256 == row.sha256 }) -1L else corpusTraces.insert(row)
    }

    override suspend fun traceBySha256(sha256: String): CorpusTraceRow? =
        db.read { corpusTraces.values().firstOrNull { it.sha256 == sha256 } }

    override fun observeTraces(): Flow<List<CorpusTraceRow>> = db.observe { corpusTraces.values() }

    override suspend fun deleteTrace(id: Long): Boolean = db.write { corpusTraces.delete(id) }

    override suspend fun upsertResults(rows: List<CorpusResultRow>) = db.write {
        rows.forEach { checkReplayRun(it.runId, "corpus_results") }
        rows.forEach { corpusResults.put(it) }
    }

    override suspend fun results(runId: Long): List<CorpusResultRow> = db.read {
        corpusResults.values().filter { it.runId == runId }.sortedWith(compareBy({ it.analyzerId }, { it.analyzerVersion }))
    }
}

/** In-memory [ResearchAuditDao]. */
class FakeResearchAuditDao(private val db: FakeDatabase = FakeDatabase()) : ResearchAuditDao {
    private val byTime = compareBy<ResearchAuditRow>({ it.tsMs }, { it.id })

    override suspend fun insert(row: ResearchAuditRow): Long = db.write {
        checkJournal(row.journalTxn, "research_audit")
        researchAudit.insert(row)
    }

    override suspend fun between(fromMs: Long, toMs: Long): List<ResearchAuditRow> =
        db.read { researchAudit.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(byTime) }

    override fun observeRecent(limit: Int): Flow<List<ResearchAuditRow>> =
        db.observe { researchAudit.values().sortedWith(byTime.reversed()).take(limit) }
}
