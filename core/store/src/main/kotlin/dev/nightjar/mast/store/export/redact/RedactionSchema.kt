package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.export.collect.LocationFields
import dev.nightjar.mast.store.export.collect.LocationKind
import dev.nightjar.mast.store.export.collect.RecordType

/** How the default profile treats one field. */
internal enum class FieldKind {
    /** Structure: ids, times, codes. Only the own identifiers are replaced, in the field and below it. */
    KEEP,

    /** Free text. Own identifiers and the pattern rules, in the field and below it. */
    TEXT,

    /** Lower-case hex of bytes. Own identifiers in decimal, hex and BCD forms. */
    HEX,

    /** A latitude or longitude in degrees times 10^7: rounded to 0.01 degree. */
    COORDINATE_E7,

    /** One index of a map tile `<stem>_z`, `<stem>_x`, `<stem>_y`: the tile is made coarser. */
    TILE_INDEX,

    /** A learned place key: rounded when it is a coordinate pair, else masked. */
    PLACE_KEY,

    /**
     * A cell key such as `lte:001-01:1001:100200345`. The cell ID is masked like any long number in
     * text (the mask and its last 2 digits), so a cell key reads the same as the masked cluster in
     * a finding. The network type, the PLMN and the area code stay. Own identifiers are replaced.
     */
    CELL_KEY,
}

/**
 * The field kinds of each record type that the collector writes. A field path is a list of keys
 * joined by `.`, and a key that ends in `[]` names every element of an array (the same notation as
 * [LocationFields]). The location fields come from [LocationFields] and are not repeated here.
 *
 * A field that is not in this table is unknown. The default profile redacts an unknown field: text is
 * scanned with all rules, a large integer is masked and a `_hex` field is scanned for own identifiers.
 * A record type that is not in this table has only unknown fields.
 */
internal object RedactionSchema {

    private val INCIDENT = keep(
        "id", "kind", "verdict", "verdict_max", "verdict_pre_gate", "state",
        "opened_ms", "last_ms", "closed_ms", "fold_count", "user_verdict", "user_verdict_ms",
        "reviewed_ms", "rule_version", "sim_ids[]", "cells[].role",
        "gates[].gate_id", "gates[].fired_ms", "actions[].id", "actions[].feature_id",
        "actions[].journal_txn", "actions[].initiated_by", "actions[].outcome", "actions[].ts_ms",
    ) + text("gates[].detail") + cellKey("primary_cell_key", "cells[].cell_key")

    private val FINDING = keep(
        "id", "incident_id", "analyzer_id", "analyzer_version", "analyzer_origin", "signal_id",
        "strength", "reason_key", "sim_id", "ts_ms", "replay_run_id",
        "evidence_event_ids[]",
    ) + text("gates_evaluated") + cellKey("cell_key")

    private val EVENT = keep(
        "id", "boot_id", "source", "seq", "ts_elapsed_ns", "ts_ms", "sim_id", "confidence", "backend",
        "type", "schema_version", "qdb_ref",
    ) + hex("payload_hex", "raw_refs_hex") + cellKey("cell_key")

    private val GAP = keep("origin", "cause", "scope", "id", "start_ms", "end_ms", "sim_id", "ref_id", "count")

    private val RESTART = keep("id", "ts_ms", "ssr_count", "crash_marker_ref", "event_id") +
        text("reason") + cellKey("cell_key")

    private val JOURNAL = keep(
        "txn_id", "feature_id", "action_id", "mechanism", "sim_id", "prev_absent", "state", "trigger",
        "risky", "watchdog_until_ms", "revert_of_txn", "begun_ms", "committed_ms", "reverted_ms",
    ) + text("target", "abort_reason") + hex("prev_value_hex", "new_value_hex", "readback_hex")

    private val DOWNLOAD = keep(
        "id", "ts_ms", "job_id", "purpose", "host", "method", "bytes_in", "bytes_out", "status",
        "duration_ms", "region_box_state",
    ) + text("blocked_reason")

    // The place of an arrival comes from LocationFields.
    private val ARRIVAL = keep("ts_ms", "sim_id", "mcc", "reason", "off_minutes")

    private val BY_TYPE: Map<String, Map<String, FieldKind>> = run {
        val base = mapOf(
            RecordType.INCIDENT to INCIDENT,
            RecordType.FINDING to FINDING,
            RecordType.EVENT to EVENT,
            RecordType.GAP to GAP,
            RecordType.RESTART to RESTART,
            RecordType.JOURNAL to JOURNAL,
            RecordType.DOWNLOAD to DOWNLOAD,
            RecordType.ARRIVAL to ARRIVAL,
        )
        (base.keys + LocationFields.BY_TYPE.keys).associateWith { type ->
            base[type].orEmpty() + LocationFields.forType(type).mapValues { (_, kind) -> kind.toFieldKind() }
        }
    }

    /** The kind of the field at [path] of a record of [type], or null when the field is unknown. */
    fun kindOf(type: String, path: String): FieldKind? = BY_TYPE[type]?.get(path)

    private fun LocationKind.toFieldKind(): FieldKind = when (this) {
        LocationKind.PLACE_KEY -> FieldKind.PLACE_KEY
        LocationKind.COORDINATE_E7 -> FieldKind.COORDINATE_E7
        LocationKind.TILE_INDEX -> FieldKind.TILE_INDEX
        LocationKind.FREE_TEXT -> FieldKind.TEXT
    }

    private fun keep(vararg paths: String) = paths.associateWith { FieldKind.KEEP }

    private fun text(vararg paths: String) = paths.associateWith { FieldKind.TEXT }

    private fun hex(vararg paths: String) = paths.associateWith { FieldKind.HEX }

    private fun cellKey(vararg paths: String) = paths.associateWith { FieldKind.CELL_KEY }
}
