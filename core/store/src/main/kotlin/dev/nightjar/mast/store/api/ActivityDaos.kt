package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/** The notification log. */
interface NotificationLogDao {
    suspend fun insert(row: NotificationRow): Long

    /** Returns false when no such row exists. */
    suspend fun markDelivered(id: Long, deliveredMs: Long): Boolean

    /**
     * Number of rows of this kind with `tsMs >= sinceMs`. A null [simId] counts every SIM.
     * Rate limits use this count.
     */
    suspend fun countSince(kind: String, sinceMs: Long, simId: Long? = null): Int

    suspend fun forIncident(incidentId: Long): List<NotificationRow>

    suspend fun forDigest(digestId: Long): List<NotificationRow>

    suspend fun between(fromMs: Long, toMs: Long): List<NotificationRow>

    /**
     * The rows held for the morning digest, oldest first, at most [limit] (1 or more): kind
     * `suppressed`, reason `frequency`, no digest ID and no delivery time.
     */
    suspend fun heldForDigest(limit: Int): List<NotificationRow>

    /**
     * In one transaction: inserts one row of kind `digest` at [atMs], with the delivery time [atMs]
     * when [delivered] is true, and sets the ID of that row as the digest ID of the row itself and of
     * each row in [rowIds]. Returns the digest ID. A row ID that does not exist is skipped.
     */
    suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long
}

/** The mute log. */
interface MuteDao {
    suspend fun insert(row: MuteRow): Long

    /** Sets the unmute time. Returns false when no such mute exists. */
    suspend fun unmute(id: Long, unmutedMs: Long): Boolean

    /** Mutes in force at [nowMs] (see [MuteRow.activeAt]), ordered by `mutedMs`. */
    suspend fun activeAt(nowMs: Long): List<MuteRow>

    /** Every mute, newest first. */
    fun observeAll(): Flow<List<MuteRow>>
}

/** The export log and the wipe log. */
interface ExportLogDao {
    suspend fun insertExport(row: ExportRow): Long

    /** Every export, newest first. */
    fun observeExports(): Flow<List<ExportRow>>

    /**
     * Makes the export [id] describe the file that is kept: its SHA-256 and size. Used when a
     * single file (PDF, pcap, text) is made from the bundle and the bundle is deleted. Returns the
     * number of rows changed: 0 when no such export exists.
     */
    suspend fun updateExportFile(id: Long, fileSha256: String, sizeBytes: Long): Int

    suspend fun insertWipe(row: WipeLogRow): Long

    /** Every wipe, newest first. */
    suspend fun wipes(): List<WipeLogRow>
}

/** Replay runs. Their findings are in [FindingDao]. */
interface ReplayDao {
    suspend fun insertRun(row: ReplayRunRow): Long

    /** Replaces the run with the same id. Returns false when no such run exists. */
    suspend fun updateRun(row: ReplayRunRow): Boolean

    suspend fun run(id: Long): ReplayRunRow?

    fun observeRun(id: Long): Flow<ReplayRunRow?>

    /** Runs in state queued or running, oldest first. */
    suspend fun unfinished(): List<ReplayRunRow>

    /** Every run, newest first. */
    fun observeRuns(): Flow<List<ReplayRunRow>>

    /** Deletes the run with its replay findings and corpus results. Returns false when no such run exists. */
    suspend fun deleteRun(id: Long): Boolean
}

/** Labelled traces and their scores. */
interface CorpusDao {
    /** Inserts a trace. A trace with an existing SHA-256 is ignored and the result is -1. */
    suspend fun insertTrace(row: CorpusTraceRow): Long

    suspend fun traceBySha256(sha256: String): CorpusTraceRow?

    /** Every trace, ordered by id. */
    fun observeTraces(): Flow<List<CorpusTraceRow>>

    /** Returns false when no such trace exists. */
    suspend fun deleteTrace(id: Long): Boolean

    /** Inserts results, or replaces rows with the same (runId, analyzerId, analyzerVersion). */
    suspend fun upsertResults(rows: List<CorpusResultRow>)

    /** Results of the run, ordered by analyzer id, then version. */
    suspend fun results(runId: Long): List<CorpusResultRow>
}

/** The research-tool audit log. */
interface ResearchAuditDao {
    suspend fun insert(row: ResearchAuditRow): Long

    suspend fun between(fromMs: Long, toMs: Long): List<ResearchAuditRow>

    /** The newest [limit] entries, newest first. */
    fun observeRecent(limit: Int): Flow<List<ResearchAuditRow>>
}
