package dev.nightjar.mast.store.api

// Rows of the core, events and raw-evidence tables.
//
// Conventions for every row class in this package:
// - Fields map column for column to the table, in the same order, in camelCase.
// - `*Ms` is UTC epoch milliseconds. `*Ns` is elapsedRealtimeNanos within the row's boot id.
// - An `id` of 0 on insert means "let the database assign it". Insert methods return the new id.
// - Text enum columns hold stable lower-case keys (see the key objects next to each row).
// - IMSI, IMEI, MSISDN and ICCID never appear in clear. Only hashes or masked tails.

/** One `schema_meta` row: a store-wide key and value. */
data class SchemaMetaRow(val key: String, val value: String) {
    companion object {
        const val KEY_SCHEMA_VERSION: String = "schema_version"
        const val KEY_CREATED_MS: String = "created_ms"
        const val KEY_LAST_VACUUM_MS: String = "last_vacuum_ms"
    }
}

/** One `sims` row: a SIM the phone has seen, keyed by the ICCID hash. */
data class SimRow(
    val id: Long = 0,
    val iccidHash: String,
    /** Last 4 digits of the ICCID, for display only. */
    val iccidTail: String? = null,
    /** Last known slot (0 or 1). Null when the SIM is removed. */
    val slot: Int? = null,
    /** Last Android subscription id. */
    val subId: Int? = null,
    /** Home network as "mcc-mnc", for example "001-01". */
    val homePlmn: String? = null,
    val operatorName: String? = null,
    /** Design-token key. The SIM has the same colour on every screen. */
    val chipColor: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val active: Boolean = true,
)

/** One `events` row: a normalized event with its decoded body. */
data class EventRow(
    val id: Long = 0,
    val bootId: String,
    /** Source enum code from the event contract. */
    val source: Int,
    /** Monotonic sequence per source. With [bootId] and [source] it is unique. */
    val seq: Long,
    val tsElapsedNs: Long,
    val tsMs: Long,
    val simId: Long? = null,
    /** Confidence enum code from the event contract. */
    val confidence: Int,
    /** Backend key, for example "qualcomm", "aosp" or "oplus". */
    val backend: String,
    /** Field number of the event body in the normalized event message. */
    val type: Int,
    /** Schema version of the normalized event message. */
    val schemaVersion: Int,
    /** Serialized body message. */
    val payload: Blob,
    /** Packed varint list of bridge ring references. */
    val rawRefs: Blob? = null,
    /** Decode map id (F3 source). */
    val qdbRef: String? = null,
    /** Serving cell key at event time. */
    val cellKey: String? = null,
)

/** One `raw_frames` row: raw bytes copied out of the bridge ring for evidence. */
data class RawFrameRow(
    val id: Long = 0,
    val bootId: String,
    /** Bridge ring reference. Unique per boot. */
    val rawRef: Long,
    val tsMs: Long,
    /** Codec key: see [RawCodec]. */
    val codec: String,
    /** DIAG log code or F3 SSID where applicable. */
    val logCode: Int? = null,
    /** True for SIM-card content. Such frames are always dropped on export. */
    val identifierBearing: Boolean = false,
    /** False when the ring was overwritten before the copy. */
    val available: Boolean = true,
    val bytes: Blob? = null,
)

/** Codec keys of [RawFrameRow.codec]. */
object RawCodec {
    const val DIAG_HDLC: String = "diag_hdlc"
    const val QMI: String = "qmi"
    const val OKL: String = "okl"
    const val HAL: String = "hal"
    const val FW: String = "fw"
}

/** One `raw_slices` row: an encrypted capture file (QMDL or PCAP) for a time range. */
data class RawSliceRow(
    val id: Long = 0,
    /** "qmdl" or "pcap". */
    val kind: String,
    val fromMs: Long,
    val toMs: Long,
    /** File name under filesDir/slices/. The file is encrypted. */
    val fileName: String,
    val sizeBytes: Long,
    /** SHA-256 of the plaintext, hex. */
    val sha256: String,
    val incidentId: Long? = null,
    /** "incident" or "on_demand". */
    val reason: String,
    /** See [RawSliceState]. */
    val state: String,
    val createdMs: Long,
)

/** State keys of [RawSliceRow.state]. */
object RawSliceState {
    const val WRITING: String = "writing"
    const val COMPLETE: String = "complete"
    const val FAILED: String = "failed"
}

/** One `pins` row: a time range that retention never deletes by age. */
data class PinRow(
    val id: Long = 0,
    val incidentId: Long? = null,
    val fromMs: Long,
    val toMs: Long,
    /** Null means all SIMs. */
    val simId: Long? = null,
    /** See [PinReason]. */
    val reason: String,
    val createdMs: Long,
) {
    /** True when [tsMs] is inside the pin and the pin covers [simId]. */
    fun covers(tsMs: Long, simId: Long?): Boolean =
        tsMs in fromMs..toMs && (this.simId == null || this.simId == simId)
}

/** Reason keys of [PinRow.reason]. */
object PinReason {
    const val INCIDENT_WINDOW: String = "incident_window"
    const val USER: String = "user"
}

/** One `pinned_events` row: a single event kept as evidence for an incident. */
data class PinnedEventRow(val incidentId: Long, val eventId: Long)
