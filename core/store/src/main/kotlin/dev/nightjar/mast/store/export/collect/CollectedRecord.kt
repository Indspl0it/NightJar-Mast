package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.RECORD_TYPES

/**
 * One record before redaction and chaining. The bundle writer passes [data] through the redaction
 * engine and then appends `type`, `ts` and the redacted data to the hash chain.
 *
 * Data conventions, shared by every record type:
 * - Keys are snake_case. Every key of a type is always present. An unknown or absent value is JSON
 *   null, never 0 or an empty string.
 * - Numbers are integers. A Long outside the exact JSON integer range is written as decimal text.
 * - Byte fields have keys that end in `_hex` and hold lower-case hex. The redaction engine scans them.
 * - SIMs appear only as the local `sim_id`. No ICCID hash, IMSI, IMEI or MSISDN is copied in.
 *
 * @property type one of the chain record types, see [RecordType].
 * @property ts UTC epoch milliseconds that order the record in the export.
 */
data class CollectedRecord(val type: String, val ts: Long, val data: JsonObject) {
    init {
        require(type in RECORD_TYPES) { "Unknown record type: $type" }
    }
}

/** The record types the collector writes. Each one is in the chain's set of record types. */
object RecordType {
    const val INCIDENT: String = "incident"
    const val FINDING: String = "finding"
    const val EVENT: String = "event"
    const val GAP: String = "gap"
    const val RESTART: String = "restart"
    const val JOURNAL: String = "journal"
    const val DOWNLOAD: String = "download"
    const val ARRIVAL: String = "arrival"
}

/**
 * Values of the `origin` key of a gap record.
 *
 * A gap marks data that the export does not hold. A [MONITORING] gap is a stored time when NightJar
 * could not see the modem. An [EXPORT] gap is data the collector looked for and did not find, or did
 * not copy because of a limit.
 */
object GapOrigin {
    const val MONITORING: String = "monitoring"
    const val EXPORT: String = "export"
}

/** Values of the `cause` key of an export gap. Monitoring gaps keep the stored cause key. */
object ExportGapCause {
    /** A selected incident is no longer in the store. */
    const val INCIDENT_UNAVAILABLE: String = "incident_unavailable"

    /** Evidence or pinned events are no longer in the store, for example because they aged out. */
    const val EVIDENCE_UNAVAILABLE: String = "evidence_unavailable"

    /** An action names a journal transaction that is no longer in the store. */
    const val JOURNAL_UNAVAILABLE: String = "journal_unavailable"

    /** The collector stopped copying rows of one kind at a size limit. */
    const val EXPORT_LIMIT: String = "export_limit"
}

/** Values of the `scope` key of an export gap: the kind of data that is missing. */
object ExportGapScope {
    const val INCIDENTS: String = "incidents"
    const val FINDINGS: String = "findings"
    const val EVIDENCE: String = "evidence"
    const val PINNED_EVENTS: String = "pinned_events"
    const val EVENTS: String = "events"
    const val JOURNAL: String = "journal"
    const val MONITORING_GAPS: String = "monitoring_gaps"
    const val RESTARTS: String = "restarts"
    const val DOWNLOADS: String = "downloads"
    const val ARRIVALS: String = "arrivals"
}
