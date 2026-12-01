package dev.nightjar.mast.store.incidents

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.activity.ReplayRunEntity
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.events.SimEntity

// Room entities of the incident and finding tables.
// Column order, types, defaults, foreign keys and index names follow the frozen schema version 1.

/** One incident: a group of findings with one verdict. */
@Entity(
    tableName = "incidents",
    indices = [
        Index(value = ["state", "verdict"], name = "idx_incidents_state_verdict"),
        Index(value = ["opened_ms"], name = "idx_incidents_opened"),
        Index(value = ["signature_hash", "last_ms"], name = "idx_incidents_signature"),
    ],
)
data class IncidentEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id") val id: Long = 0,
    /** Incident type key, for example "forced_2g" or "info". */
    @ColumnInfo(name = "kind") val kind: String,
    /** Current verdict after context gates: 0 info, 1 suspicious, 2 threat. */
    @ColumnInfo(name = "verdict") val verdict: Int,
    /** Highest verdict reached. */
    @ColumnInfo(name = "verdict_max") val verdictMax: Int,
    /** Verdict before context gates. */
    @ColumnInfo(name = "verdict_pre_gate") val verdictPreGate: Int,
    /** "open" or "closed". */
    @ColumnInfo(name = "state") val state: String,
    /** Folding key: signal set plus tower. */
    @ColumnInfo(name = "signature_hash") val signatureHash: String,
    @ColumnInfo(name = "primary_cell_key") val primaryCellKey: String?,
    @ColumnInfo(name = "opened_ms") val openedMs: Long,
    @ColumnInfo(name = "last_ms") val lastMs: Long,
    @ColumnInfo(name = "closed_ms") val closedMs: Long?,
    @ColumnInfo(name = "fold_count", defaultValue = "1") val foldCount: Int,
    /** "useful" or "false_alarm". */
    @ColumnInfo(name = "user_verdict") val userVerdict: String?,
    @ColumnInfo(name = "user_verdict_ms") val userVerdictMs: Long?,
    @ColumnInfo(name = "reviewed_ms") val reviewedMs: Long?,
    /** Correlation rule-set version. */
    @ColumnInfo(name = "rule_version") val ruleVersion: String,
)

/** A SIM linked to an incident. */
@Entity(
    tableName = "incident_sims",
    primaryKeys = ["incident_id", "sim_id"],
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [Index(value = ["sim_id"], name = "idx_incident_sims_sim")],
)
data class IncidentSimEntity(
    @ColumnInfo(name = "incident_id") val incidentId: Long,
    @ColumnInfo(name = "sim_id") val simId: Long,
)

/** A cell linked to an incident in one role. */
@Entity(
    tableName = "incident_cells",
    primaryKeys = ["incident_id", "cell_key", "role"],
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["cell_key"], name = "idx_incident_cells_cell")],
)
data class IncidentCellEntity(
    @ColumnInfo(name = "incident_id") val incidentId: Long,
    @ColumnInfo(name = "cell_key") val cellKey: String,
    /** "serving", "source", "target" or "neighbour". */
    @ColumnInfo(name = "role") val role: String,
)

/** A context gate that fired for an incident. */
@Entity(
    tableName = "incident_gates",
    primaryKeys = ["incident_id", "gate_id"],
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class IncidentGateEntity(
    @ColumnInfo(name = "incident_id") val incidentId: Long,
    /** Gate key, for example "attach_window" or "second_sim_witness". */
    @ColumnInfo(name = "gate_id") val gateId: String,
    @ColumnInfo(name = "fired_ms") val firedMs: Long,
    /** For example the witness SIM or the learned-2G place key. */
    @ColumnInfo(name = "detail") val detail: String?,
)

/** A protective action taken for an incident. */
@Entity(
    tableName = "incident_actions",
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(entity = JournalEntity::class, parentColumns = ["txn_id"], childColumns = ["journal_txn"]),
    ],
    indices = [Index(value = ["incident_id"], name = "idx_incident_actions_incident")],
)
data class IncidentActionEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "incident_id") val incidentId: Long,
    /** Feature or action plugin id. */
    @ColumnInfo(name = "feature_id") val featureId: String,
    @ColumnInfo(name = "journal_txn") val journalTxn: String?,
    /** "user", "policy" or "notification". */
    @ColumnInfo(name = "initiated_by") val initiatedBy: String,
    /** "applied", "failed", "vetoed" or "reverted". */
    @ColumnInfo(name = "outcome") val outcome: String,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
)

/** One analyzer result. A null replay run id means a live finding. */
@Entity(
    tableName = "findings",
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
        ForeignKey(
            entity = ReplayRunEntity::class,
            parentColumns = ["id"],
            childColumns = ["replay_run_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["incident_id"], name = "idx_findings_incident"),
        Index(value = ["signal_id", "ts_ms"], name = "idx_findings_signal_ts"),
        Index(value = ["replay_run_id"], name = "idx_findings_replay"),
    ],
)
data class FindingEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id") val id: Long = 0,
    @ColumnInfo(name = "incident_id") val incidentId: Long?,
    @ColumnInfo(name = "analyzer_id") val analyzerId: String,
    @ColumnInfo(name = "analyzer_version") val analyzerVersion: Int,
    /** "bundled" or "local_plugin". */
    @ColumnInfo(name = "analyzer_origin") val analyzerOrigin: String,
    /** Verdict-model signal key. */
    @ColumnInfo(name = "signal_id") val signalId: String,
    /** Analyzer severity. Never shown to users. */
    @ColumnInfo(name = "severity") val severity: String,
    /** "weak", "medium" or "strong". */
    @ColumnInfo(name = "strength") val strength: String,
    @ColumnInfo(name = "reason_key") val reasonKey: String,
    @ColumnInfo(name = "sim_id") val simId: Long?,
    @ColumnInfo(name = "cell_key") val cellKey: String?,
    @ColumnInfo(name = "ts_ms") val tsMs: Long,
    /** JSON list of {gate, fired}. */
    @ColumnInfo(name = "gates_evaluated") val gatesEvaluated: String,
    @ColumnInfo(name = "replay_run_id") val replayRunId: Long?,
)

/** An event that supports a finding. The event id has no foreign key, because events age out unless pinned. */
@Entity(
    tableName = "finding_evidence",
    primaryKeys = ["finding_id", "event_id"],
    foreignKeys = [
        ForeignKey(
            entity = FindingEntity::class,
            parentColumns = ["id"],
            childColumns = ["finding_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["event_id"], name = "idx_finding_evidence_event")],
)
data class FindingEvidenceEntity(
    @ColumnInfo(name = "finding_id") val findingId: Long,
    @ColumnInfo(name = "event_id") val eventId: Long,
    @ColumnInfo(name = "seq") val seq: Int,
)
