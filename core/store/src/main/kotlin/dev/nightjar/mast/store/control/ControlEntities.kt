package dev.nightjar.mast.store.control

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.RoomWarnings
import dev.nightjar.mast.store.events.SimEntity

// Room entities of the control-state tables: baselines, analyzer checkpoints, policy, desired
// state, the enforcement journal and partition backups.
//
// Columns follow the schema column for column, in the same order. Index names match the schema.
// A table-level UNIQUE constraint of the schema is a unique index here, because Room has no other
// way to express it. Booleans are INTEGER 0/1. BLOB columns are ByteArray; the mappers in
// ControlMappers.kt convert them to the immutable Blob type of the public rows.
// A sim id of -1 means "all SIMs" or "SIM-independent". Only baselines has a foreign key to sims,
// because the other tables use -1 rows that have no sims row.

/** A learned baseline of one metric for one SIM, network, area and weekday-hour bin. */
@Entity(
    tableName = "baselines",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [
        Index(
            value = ["sim_id", "plmn", "metric", "area_key", "bin"],
            name = "idx_baselines_sim_plmn_metric_area_bin",
            unique = true,
        ),
    ],
)
data class BaselineEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "sim_id")
    val simId: Long,
    @ColumnInfo(name = "plmn")
    val plmn: String,
    /** Metric key, for example "si_rereads_per_hour" or "rejects_per_hour:<class>". */
    @ColumnInfo(name = "metric")
    val metric: String,
    /** Optional cell-cluster key. Empty means the whole operator. */
    @ColumnInfo(name = "area_key", defaultValue = "''")
    val areaKey: String,
    /** 0 to 167 for weekday and hour, or -1 for global. */
    @ColumnInfo(name = "bin")
    val bin: Int,
    /** Median, MAD, EWMA and sample count. */
    @ColumnInfo(name = "stats")
    val stats: ByteArray,
    /** "learning" or "ready". */
    @ColumnInfo(name = "learning_state")
    val learningState: String,
    @ColumnInfo(name = "learning_days")
    val learningDays: Int,
    @ColumnInfo(name = "updated_ms")
    val updatedMs: Long,
)

/** The checkpoint of one analyzer for one SIM. Sim id -1 means SIM-independent. */
@Entity(tableName = "analyzer_state", primaryKeys = ["analyzer_id", "sim_id"])
data class AnalyzerStateEntity(
    @ColumnInfo(name = "analyzer_id")
    val analyzerId: String,
    /** The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long,
    @ColumnInfo(name = "analyzer_version")
    val analyzerVersion: Int,
    @ColumnInfo(name = "state")
    val state: ByteArray,
    @ColumnInfo(name = "last_seq")
    val lastSeq: Long?,
    @ColumnInfo(name = "checkpoint_ms")
    val checkpointMs: Long,
)

/**
 * The long-lived history of one analyzer for one SIM slot. The slot -1 means the device, not one
 * SIM. The column has no foreign key: the history must outlive a SIM row, and a SIM swap while the
 * phone is off is seen by comparing the stored hashes with the next SIM.
 */
@Entity(tableName = "analyzer_history", primaryKeys = ["sim_slot", "analyzer_id"])
data class AnalyzerHistoryEntity(
    @ColumnInfo(name = "sim_slot")
    val simSlot: Long,
    @ColumnInfo(name = "analyzer_id")
    val analyzerId: String,
    @ColumnInfo(name = "codec_version")
    val codecVersion: Int,
    @ColumnInfo(name = "payload")
    val payload: ByteArray,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
)

/** The protection level of one SIM. Sim id -1 is the global row. */
@Entity(tableName = "policy_state")
data class PolicyStateEntity(
    @PrimaryKey
    /* The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long,
    /** "watch", "guard" or "lockdown". */
    @ColumnInfo(name = "level")
    val level: String,
    @ColumnInfo(name = "lockdown_active", defaultValue = "0")
    val lockdownActive: Boolean,
    /** "one_hour", "here" or "until_stop". */
    @ColumnInfo(name = "lockdown_end_kind")
    val lockdownEndKind: String?,
    /** End time in ms, or a place id. */
    @ColumnInfo(name = "lockdown_end_value")
    val lockdownEndValue: String?,
    @ColumnInfo(name = "lockdown_started_ms")
    val lockdownStartedMs: Long?,
    @ColumnInfo(name = "updated_ms")
    val updatedMs: Long,
)

/** A shield override of one feature. Sim id -1 means all SIMs. */
@Entity(tableName = "policy_overrides", primaryKeys = ["sim_id", "feature_id"])
data class PolicyOverrideEntity(
    /** The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long,
    @ColumnInfo(name = "feature_id")
    val featureId: String,
    /** JSON value. */
    @ColumnInfo(name = "value")
    val value: String,
    @ColumnInfo(name = "set_ms")
    val setMs: Long,
)

/** A policy trigger: when its condition holds, its overlay applies. */
@Entity(tableName = "policy_triggers")
data class PolicyTriggerEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** "schedule", "geofence", "wifi", "incident" or "manual". */
    @ColumnInfo(name = "kind")
    val kind: String,
    /** JSON configuration. */
    @ColumnInfo(name = "config")
    val config: String,
    /** JSON object of feature to value. */
    @ColumnInfo(name = "overlay")
    val overlay: String,
    @ColumnInfo(name = "enabled")
    val enabled: Boolean,
    @ColumnInfo(name = "active", defaultValue = "0")
    val active: Boolean,
    @ColumnInfo(name = "last_change_ms")
    val lastChangeMs: Long?,
)

/** The last computed desired value of one feature for one SIM. */
@Entity(tableName = "desired_state", primaryKeys = ["sim_id", "feature_id"])
data class DesiredStateEntity(
    /** The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long,
    @ColumnInfo(name = "feature_id")
    val featureId: String,
    @ColumnInfo(name = "value")
    val value: String,
    /**
     * The merge layer that decided the value: "safety" (held back because a needed capability does
     * not work, the install level is too low or a hold applies), "lockdown", "override",
     * "overlay:<id>" or "preset".
     */
    @ColumnInfo(name = "source")
    val source: String,
    @ColumnInfo(name = "computed_ms")
    val computedMs: Long,
)

/**
 * One enforcement transaction in the write-ahead journal.
 *
 * A revert points at the transaction it reverts. The schema has no index on that column, so the
 * Room warning about a missing foreign-key index is suppressed on purpose.
 */
@Suppress(RoomWarnings.MISSING_INDEX_ON_FOREIGN_KEY_CHILD)
@Entity(
    tableName = "journal",
    foreignKeys = [
        ForeignKey(
            entity = JournalEntity::class,
            parentColumns = ["txn_id"],
            childColumns = ["revert_of_txn"],
        ),
    ],
    indices = [
        Index(value = ["state"], name = "idx_journal_state"),
        Index(value = ["feature_id", "begun_ms"], name = "idx_journal_feature"),
    ],
)
data class JournalEntity(
    /** The transaction ID as unsigned decimal text. See `TxnId.toText`. */
    @PrimaryKey
    @ColumnInfo(name = "txn_id")
    val txnId: String,
    @ColumnInfo(name = "feature_id")
    val featureId: String,
    @ColumnInfo(name = "action_id")
    val actionId: String,
    /** "framework", "hal", "nv", "qmi", "hook", "firewall" or "research". */
    @ColumnInfo(name = "mechanism")
    val mechanism: String,
    /** Path, API or item. */
    @ColumnInfo(name = "target")
    val target: String,
    /** The SIM slot, counted from zero. The value -1 means the device, not one SIM. This column has no foreign key. */
    @ColumnInfo(name = "sim_id")
    val simId: Long?,
    @ColumnInfo(name = "prev_value")
    val prevValue: ByteArray?,
    /** True when the target did not exist before. */
    @ColumnInfo(name = "prev_absent", defaultValue = "0")
    val prevAbsent: Boolean,
    @ColumnInfo(name = "new_value")
    val newValue: ByteArray?,
    @ColumnInfo(name = "readback")
    val readback: ByteArray?,
    /** "begun", "aborted", "committed", "failed" or "reverted". */
    @ColumnInfo(name = "state")
    val state: String,
    /** "preset", "override", "trigger:<id>", "lockdown", "research" or "restore_all". */
    @ColumnInfo(name = "trigger")
    val trigger: String,
    @ColumnInfo(name = "abort_reason")
    val abortReason: String?,
    @ColumnInfo(name = "risky", defaultValue = "0")
    val risky: Boolean,
    @ColumnInfo(name = "watchdog_until_ms")
    val watchdogUntilMs: Long?,
    @ColumnInfo(name = "revert_of_txn")
    val revertOfTxn: String?,
    @ColumnInfo(name = "begun_ms")
    val begunMs: Long,
    @ColumnInfo(name = "committed_ms")
    val committedMs: Long?,
    @ColumnInfo(name = "reverted_ms")
    val revertedMs: Long?,
)

/** A backup of one modem or device partition in app-private storage. */
@Entity(
    tableName = "backups",
    indices = [
        Index(value = ["partition", "ts_ms"], name = "idx_backups_partition_ts"),
    ],
)
data class BackupEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** For example "modemst1", "modemst2", "fsg" or "persist". */
    @ColumnInfo(name = "partition")
    val partition: String,
    @ColumnInfo(name = "sha256")
    val sha256: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    /** App-private path. */
    @ColumnInfo(name = "location")
    val location: String,
    @ColumnInfo(name = "modem_build")
    val modemBuild: String?,
    @ColumnInfo(name = "verified_ms")
    val verifiedMs: Long?,
    @ColumnInfo(name = "exported_ms")
    val exportedMs: Long?,
)
