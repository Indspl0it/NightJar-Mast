package dev.nightjar.mast.store.events

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import dev.nightjar.mast.store.incidents.IncidentEntity

// Room entities of the core, events and raw-evidence tables.
//
// Columns follow the schema column for column, in the same order. Index names match the schema.
// A table-level UNIQUE constraint of the schema is a unique index here, because Room has no other
// way to express it. Booleans are INTEGER 0/1. BLOB columns are ByteArray; the mappers in
// EventMappers.kt convert them to the immutable Blob type of the public rows.

/** Store-wide keys and values: schema version, creation time, last vacuum time. */
@Entity(tableName = "schema_meta")
data class SchemaMetaEntity(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,
    @ColumnInfo(name = "value")
    val value: String,
)

/** A SIM the phone has seen. The ICCID is stored only as a hash and a 4-digit display tail. */
@Entity(
    tableName = "sims",
    indices = [
        Index(value = ["iccid_hash"], name = "idx_sims_iccid_hash", unique = true),
        Index(value = ["slot"], name = "idx_sims_slot"),
    ],
)
data class SimEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "iccid_hash")
    val iccidHash: String,
    /** Last 4 digits, display only. */
    @ColumnInfo(name = "iccid_tail")
    val iccidTail: String?,
    /** Last known slot (0 or 1). Null when the SIM is removed. */
    @ColumnInfo(name = "slot")
    val slot: Int?,
    /** Last Android subscription id. */
    @ColumnInfo(name = "sub_id")
    val subId: Int?,
    /** Home network as "mcc-mnc". */
    @ColumnInfo(name = "home_plmn")
    val homePlmn: String?,
    @ColumnInfo(name = "operator_name")
    val operatorName: String?,
    /** Design-token key. The SIM has the same colour on every screen. */
    @ColumnInfo(name = "chip_color")
    val chipColor: String,
    @ColumnInfo(name = "first_seen_ms")
    val firstSeenMs: Long,
    @ColumnInfo(name = "last_seen_ms")
    val lastSeenMs: Long,
    @ColumnInfo(name = "active", defaultValue = "1")
    val active: Boolean,
)

/** A normalized event with its decoded body. */
@Entity(
    tableName = "events",
    foreignKeys = [
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [
        Index(value = ["boot_id", "source", "seq"], name = "idx_events_boot_source_seq", unique = true),
        Index(value = ["ts_ms"], name = "idx_events_ts"),
        Index(value = ["sim_id", "type", "ts_ms"], name = "idx_events_sim_type_ts"),
        Index(value = ["cell_key", "ts_ms"], name = "idx_events_cell_ts"),
    ],
)
data class EventEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "boot_id")
    val bootId: String,
    /** Source enum code from the event contract. The suite source is never written. */
    @ColumnInfo(name = "source")
    val source: Int,
    /** Monotonic sequence per source. */
    @ColumnInfo(name = "seq")
    val seq: Long,
    @ColumnInfo(name = "ts_elapsed_ns")
    val tsElapsedNs: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    @ColumnInfo(name = "sim_id")
    val simId: Long?,
    /** Confidence enum code: high, medium or low. */
    @ColumnInfo(name = "confidence")
    val confidence: Int,
    /** Backend key, for example "qualcomm", "aosp" or "oplus". */
    @ColumnInfo(name = "backend")
    val backend: String,
    /** Field number of the event body in the normalized event message. */
    @ColumnInfo(name = "type")
    val type: Int,
    /** Schema version of the normalized event message. */
    @ColumnInfo(name = "schema_version")
    val schemaVersion: Int,
    /** Serialized body message (decoded). */
    @ColumnInfo(name = "payload")
    val payload: ByteArray,
    /** Packed varint list of bridge ring references. */
    @ColumnInfo(name = "raw_refs")
    val rawRefs: ByteArray?,
    /** Decode map id used for the F3 source. */
    @ColumnInfo(name = "qdb_ref")
    val qdbRef: String?,
    /** Serving cell at event time. */
    @ColumnInfo(name = "cell_key")
    val cellKey: String?,
)

/** Raw bytes copied out of the bridge ring for evidence. */
@Entity(
    tableName = "raw_frames",
    indices = [
        Index(value = ["boot_id", "raw_ref"], name = "idx_raw_frames_boot_ref", unique = true),
        Index(value = ["ts_ms"], name = "idx_raw_frames_ts"),
    ],
)
data class RawFrameEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "boot_id")
    val bootId: String,
    /** Bridge ring reference. */
    @ColumnInfo(name = "raw_ref")
    val rawRef: Long,
    @ColumnInfo(name = "ts_ms")
    val tsMs: Long,
    /** Codec key: diag_hdlc, qmi, okl, hal or fw. */
    @ColumnInfo(name = "codec")
    val codec: String,
    /** DIAG log code or F3 SSID where applicable. */
    @ColumnInfo(name = "log_code")
    val logCode: Int?,
    /** 1 for SIM-card content. Such frames are always dropped on export. */
    @ColumnInfo(name = "identifier_bearing", defaultValue = "0")
    val identifierBearing: Boolean,
    /** 0 when the ring was overwritten before the copy. */
    @ColumnInfo(name = "available", defaultValue = "1")
    val available: Boolean,
    @ColumnInfo(name = "bytes")
    val bytes: ByteArray?,
)

/** An encrypted capture file (qmdl or pcap) for a time range. */
@Entity(
    tableName = "raw_slices",
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["incident_id"], name = "idx_raw_slices_incident"),
        Index(value = ["from_ms"], name = "idx_raw_slices_from"),
    ],
)
data class RawSliceEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    /** "qmdl" or "pcap". */
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "from_ms")
    val fromMs: Long,
    @ColumnInfo(name = "to_ms")
    val toMs: Long,
    /** File name under filesDir/slices/. The file is encrypted. */
    @ColumnInfo(name = "file_name")
    val fileName: String,
    @ColumnInfo(name = "size_bytes")
    val sizeBytes: Long,
    /** SHA-256 of the plaintext. */
    @ColumnInfo(name = "sha256")
    val sha256: String,
    @ColumnInfo(name = "incident_id")
    val incidentId: Long?,
    /** "incident" or "on_demand". */
    @ColumnInfo(name = "reason")
    val reason: String,
    /** "writing", "complete" or "failed". */
    @ColumnInfo(name = "state")
    val state: String,
    @ColumnInfo(name = "created_ms")
    val createdMs: Long,
)

/** A retention exemption: an incident window or a range the user pinned. */
@Entity(
    tableName = "pins",
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(entity = SimEntity::class, parentColumns = ["id"], childColumns = ["sim_id"]),
    ],
    indices = [
        Index(value = ["from_ms", "to_ms"], name = "idx_pins_range"),
        Index(value = ["incident_id"], name = "idx_pins_incident"),
    ],
)
data class PinEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long,
    @ColumnInfo(name = "incident_id")
    val incidentId: Long?,
    @ColumnInfo(name = "from_ms")
    val fromMs: Long,
    @ColumnInfo(name = "to_ms")
    val toMs: Long,
    /** Null means all SIMs. */
    @ColumnInfo(name = "sim_id")
    val simId: Long?,
    /** "incident_window" or "user". */
    @ColumnInfo(name = "reason")
    val reason: String,
    @ColumnInfo(name = "created_ms")
    val createdMs: Long,
)

/** A single event kept as evidence for an incident (info incidents). */
@Entity(
    tableName = "pinned_events",
    primaryKeys = ["incident_id", "event_id"],
    foreignKeys = [
        ForeignKey(
            entity = IncidentEntity::class,
            parentColumns = ["id"],
            childColumns = ["incident_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = EventEntity::class,
            parentColumns = ["id"],
            childColumns = ["event_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["event_id"], name = "idx_pinned_events_event"),
    ],
)
data class PinnedEventEntity(
    @ColumnInfo(name = "incident_id")
    val incidentId: Long,
    @ColumnInfo(name = "event_id")
    val eventId: Long,
)
