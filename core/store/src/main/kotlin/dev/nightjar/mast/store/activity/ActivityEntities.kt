package dev.nightjar.mast.store.activity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.incidents.IncidentEntity

// Room entities of the activity-log tables: alerts, exports, replay and research.
//
// Columns follow the schema column for column, in the same order. Index names match the schema.
// A table-level UNIQUE constraint of the schema is a unique index here, because Room has no other
// way to express it. Booleans are INTEGER 0/1. BLOB columns are ByteArray; the mappers in
// ActivityMappers.kt convert them to the immutable Blob type of the public rows.

/** A notification that the app showed, updated or suppressed. */
@Entity(
    tableName = "notifications",
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["sim_id", "kind", "ts_ms"], name = "idx_notifications_sim_kind_ts"),
        Index(value = ["digest_id"], name = "idx_notifications_digest"),
    ],
)
data class NotificationEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    @ColumnInfo(name = "incident_id")
    val incidentId: Long?,
    /** The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long?,
    /** "heads_up", "silent", "update", "back_to_normal", "digest" or "suppressed". */
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "channel")
    val channel: String?,
    /** Verdict code of the incident at the time. */
    @ColumnInfo(name = "verdict")
    val verdict: Int?,
    /** "rate_limit", "muted", "frequency" or "setting". */
    @ColumnInfo(name = "suppressed_reason")
    val suppressedReason: String?,
    /** Groups the items delivered in one digest. */
    @ColumnInfo(name = "digest_id")
    val digestId: Long?,
    @ColumnInfo(name = "delivered_ms")
    val deliveredMs: Long?,
)

/** One mute or unmute of a signal. The table logs every change. */
@Entity(
    tableName = "mutes",
    indices = [
        Index(value = ["signal_id", "unmuted_ms"], name = "idx_mutes_signal"),
    ],
)
data class MuteEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** Signal key or incident kind. */
    @ColumnInfo(name = "signal_id")
    val signalId: String,
    /** The SIM slot, counted from zero. The value -1 means the device. Null means all SIMs. No foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long?,
    @ColumnInfo(name = "muted_ms")
    val mutedMs: Long,
    /** Null means until unmuted. */
    @ColumnInfo(name = "until_ms")
    val untilMs: Long?,
    /** "incident", "settings" or "suggestion". */
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "unmuted_ms")
    val unmutedMs: Long?,
)

/** One export of evidence or developer data. */
@Entity(tableName = "exports")
data class ExportEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    /** "evidence" or "developer". */
    @ColumnInfo(name = "kind")
    val kind: String,
    /** JSON list of incident ids. */
    @ColumnInfo(name = "incident_ids")
    val incidentIds: String?,
    @ColumnInfo(name = "from_ms")
    val fromMs: Long?,
    @ColumnInfo(name = "to_ms")
    val toMs: Long?,
    /** "default" or "unredacted". */
    @ColumnInfo(name = "redaction")
    val redaction: String,
    @ColumnInfo(name = "includes_raw", defaultValue = "0")
    val includesRaw: Boolean,
    @ColumnInfo(name = "chain_head")
    val chainHead: String?,
    @ColumnInfo(name = "file_sha256")
    val fileSha256: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
)

/** One replay of recorded data through the analyzers. */
@Entity(tableName = "replay_runs")
data class ReplayRunEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "created_ms")
    val createdMs: Long,
    /** "recorder", "qmdl_file", "pcap_file" or "corpus". */
    @ColumnInfo(name = "source")
    val source: String,
    /** Time range or file SHA-256. */
    @ColumnInfo(name = "source_ref")
    val sourceRef: String?,
    /** JSON list of {id, version, origin}. */
    @ColumnInfo(name = "analyzers")
    val analyzers: String,
    /** "queued", "running", "complete", "failed" or "cancelled". */
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "checkpoint", typeAffinity = ColumnInfo.BLOB)
    val checkpoint: ByteArray?,
    /** JSON summary per analyzer version. */
    @ColumnInfo(name = "summary")
    val summary: String?,
    @ColumnInfo(name = "finished_ms")
    val finishedMs: Long?,
) {
    // A data class with a ByteArray property needs content-based equality.
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReplayRunEntity) return false
        return id == other.id &&
            createdMs == other.createdMs &&
            source == other.source &&
            sourceRef == other.sourceRef &&
            analyzers == other.analyzers &&
            state == other.state &&
            checkpoint.contentEquals(other.checkpoint) &&
            summary == other.summary &&
            finishedMs == other.finishedMs
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + createdMs.hashCode()
        result = 31 * result + source.hashCode()
        result = 31 * result + (sourceRef?.hashCode() ?: 0)
        result = 31 * result + analyzers.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + checkpoint.contentHashCode()
        result = 31 * result + (summary?.hashCode() ?: 0)
        result = 31 * result + (finishedMs?.hashCode() ?: 0)
        return result
    }
}

/** A labelled trace for rule testing. */
@Entity(
    tableName = "corpus_traces",
    indices = [
        Index(value = ["sha256"], name = "idx_corpus_traces_sha256", unique = true),
    ],
)
data class CorpusTraceEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "name")
    val name: String,
    /** For example "srsran" or "other". */
    @ColumnInfo(name = "origin")
    val origin: String,
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    /** JSON list of {from_ms, to_ms, attack, signal_ids}. */
    @ColumnInfo(name = "labels")
    val labels: String,
    @ColumnInfo(name = "imported_ms")
    val importedMs: Long,
)

/** The score of one analyzer version in one replay run. */
@Entity(
    tableName = "corpus_results",
    primaryKeys = ["run_id", "analyzer_id", "analyzer_version"],
    foreignKeys = [
        ForeignKey(
            entity = ReplayRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class CorpusResultEntity(
    @ColumnInfo(name = "run_id")
    val runId: Long,
    @ColumnInfo(name = "analyzer_id")
    val analyzerId: String,
    @ColumnInfo(name = "analyzer_version")
    val analyzerVersion: Int,
    @ColumnInfo(name = "tp")
    val tp: Int,
    @ColumnInfo(name = "fp")
    val fp: Int,
    @ColumnInfo(name = "fn")
    val fn: Int,
    @ColumnInfo(name = "precision")
    val precision: Double?,
    @ColumnInfo(name = "recall")
    val recall: Double?,
)

/** One action in a research tool. */
@Entity(
    tableName = "research_audit",
    foreignKeys = [
        ForeignKey(entity = JournalEntity::class, parentColumns = ["txn_id"], childColumns = ["journal_txn"]),
    ],
    indices = [
        Index(value = ["ts_ms"], name = "idx_research_audit_ts"),
    ],
)
data class ResearchAuditEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    /** For example "nv_explorer", "qmi_console" or "probe". */
    @ColumnInfo(name = "tool")
    val tool: String,
    @ColumnInfo(name = "action")
    val action: String,
    @ColumnInfo(name = "target")
    val target: String?,
    @ColumnInfo(name = "is_write")
    val isWrite: Boolean,
    @ColumnInfo(name = "journal_txn")
    val journalTxn: String?,
    @ColumnInfo(name = "result")
    val result: String?,
)

/** The only record that a partial wipe leaves. */
@Entity(tableName = "wipe_log")
data class WipeLogEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    /** "older_than:<days>", "incident" or "all_history". */
    @ColumnInfo(name = "scope")
    val scope: String,
)
