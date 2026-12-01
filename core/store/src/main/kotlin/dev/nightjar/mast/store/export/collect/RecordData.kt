package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.export.chain.ChainHash
import dev.nightjar.mast.store.export.chain.JsonArray
import dev.nightjar.mast.store.export.chain.JsonBool
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonParseException
import dev.nightjar.mast.store.export.chain.JsonParser
import dev.nightjar.mast.store.export.chain.JsonString
import dev.nightjar.mast.store.export.chain.JsonValue
import dev.nightjar.mast.store.export.chain.MAX_SAFE_INTEGER

/**
 * Maps store rows to the `data` object of each record type. See [CollectedRecord] for the shared
 * conventions. Columns that hold identifiers in hashed form only (the ICCID hash, the incident folding
 * key) are not copied, because the export does not need them.
 */
internal object RecordData {

    fun incident(
        row: IncidentRow,
        simIds: List<Long>,
        cells: List<IncidentCellRow>,
        gates: List<IncidentGateRow>,
        actions: List<IncidentActionRow>,
    ): JsonObject = JsonObject(
        "id" to int(row.id),
        "kind" to text(row.kind),
        "verdict" to int(row.verdict.toLong()),
        "verdict_max" to int(row.verdictMax.toLong()),
        "verdict_pre_gate" to int(row.verdictPreGate.toLong()),
        "state" to text(row.state),
        "primary_cell_key" to str(row.primaryCellKey),
        "opened_ms" to int(row.openedMs),
        "last_ms" to int(row.lastMs),
        "closed_ms" to int(row.closedMs),
        "fold_count" to int(row.foldCount.toLong()),
        "user_verdict" to str(row.userVerdict),
        "user_verdict_ms" to int(row.userVerdictMs),
        "reviewed_ms" to int(row.reviewedMs),
        "rule_version" to text(row.ruleVersion),
        "sim_ids" to JsonArray(simIds.distinct().sorted().map { int(it) }),
        "cells" to JsonArray(
            cells.sortedWith(compareBy({ it.role }, { it.cellKey })).map {
                JsonObject("cell_key" to text(it.cellKey), "role" to text(it.role))
            },
        ),
        "gates" to JsonArray(
            gates.sortedWith(compareBy({ it.firedMs }, { it.gateId })).map {
                // The learned-2G gate stores a place key: a location. It gets its own field so the
                // redaction engine can find it. Other gate details (such as the witness SIM) stay as is.
                val isPlace = it.gateId == PLACE_KEY_GATE
                JsonObject(
                    "gate_id" to text(it.gateId),
                    "fired_ms" to int(it.firedMs),
                    "detail" to (if (isPlace) JsonNull else str(it.detail)),
                    "place_key" to (if (isPlace) str(it.detail) else JsonNull),
                )
            },
        ),
        "actions" to JsonArray(
            actions.sortedWith(compareBy({ it.tsMs }, { it.id })).map {
                JsonObject(
                    "id" to int(it.id),
                    "feature_id" to text(it.featureId),
                    "journal_txn" to str(it.journalTxn),
                    "initiated_by" to text(it.initiatedBy),
                    "outcome" to text(it.outcome),
                    "ts_ms" to int(it.tsMs),
                )
            },
        ),
    )

    /** The analyzer severity is internal and never shown to users, so it is not exported. */
    fun finding(row: FindingRow, evidenceEventIds: List<Long>): JsonObject = JsonObject(
        "id" to int(row.id),
        "incident_id" to int(row.incidentId),
        "analyzer_id" to text(row.analyzerId),
        "analyzer_version" to int(row.analyzerVersion.toLong()),
        "analyzer_origin" to text(row.analyzerOrigin),
        "signal_id" to text(row.signalId),
        "strength" to text(row.strength),
        "reason_key" to text(row.reasonKey),
        "sim_id" to int(row.simId),
        "cell_key" to str(row.cellKey),
        "ts_ms" to int(row.tsMs),
        "gates_evaluated" to embeddedJson(row.gatesEvaluated),
        "replay_run_id" to int(row.replayRunId),
        "evidence_event_ids" to JsonArray(evidenceEventIds.map { int(it) }),
    )

    /** The elapsed-time stamp can pass the exact JSON integer range on a long uptime, so it is always text. */
    fun event(row: EventRow): JsonObject = JsonObject(
        "id" to int(row.id),
        "boot_id" to text(row.bootId),
        "source" to int(row.source.toLong()),
        "seq" to int(row.seq),
        "ts_elapsed_ns" to text(row.tsElapsedNs.toString()),
        "ts_ms" to int(row.tsMs),
        "sim_id" to int(row.simId),
        "confidence" to int(row.confidence.toLong()),
        "backend" to text(row.backend),
        "type" to int(row.type.toLong()),
        "schema_version" to int(row.schemaVersion.toLong()),
        "payload_hex" to hex(row.payload),
        "raw_refs_hex" to hex(row.rawRefs),
        "qdb_ref" to str(row.qdbRef),
        "cell_key" to str(row.cellKey),
    )

    /** An open gap has a null `end_ms`: the gap had not ended when the export was made. */
    fun monitoringGap(row: MonitoringGapRow): JsonObject = JsonObject(
        "origin" to JsonString(GapOrigin.MONITORING),
        "cause" to text(row.cause),
        "scope" to JsonNull,
        "id" to int(row.id),
        "start_ms" to int(row.startMs),
        "end_ms" to int(row.endMs),
        "sim_id" to int(row.simId),
        "ref_id" to JsonNull,
        "count" to JsonNull,
    )

    /**
     * A gap the collector found. [refId] names the incident, finding or action the gap belongs to, or
     * is null. [count] is the number of missing rows, or null when the number is unknown.
     */
    fun exportGap(cause: String, scope: String, startMs: Long, refId: Long?, count: Long?): JsonObject = JsonObject(
        "origin" to JsonString(GapOrigin.EXPORT),
        "cause" to JsonString(cause),
        "scope" to JsonString(scope),
        "id" to JsonNull,
        "start_ms" to int(startMs),
        "end_ms" to JsonNull,
        "sim_id" to JsonNull,
        "ref_id" to int(refId),
        "count" to int(count),
    )

    fun restart(row: ModemRestartRow): JsonObject = JsonObject(
        "id" to int(row.id),
        "ts_ms" to int(row.tsMs),
        "reason" to str(row.reason),
        "ssr_count" to int(row.ssrCount?.toLong()),
        "cell_key" to str(row.cellKey),
        "crash_marker_ref" to int(row.crashMarkerRef),
        "event_id" to int(row.eventId),
    )

    /** An arrival: the country code, the place (a region code or a name, or null) and the gap before it. */
    fun arrival(record: ArrivalRecord): JsonObject = JsonObject(
        "ts_ms" to int(record.atMs),
        "sim_id" to int(record.sim.index.toLong()),
        "mcc" to str(record.mcc),
        "place_name" to str(record.placeName),
        "reason" to str(record.reason),
        "off_minutes" to int(record.offMinutes),
    )

    fun journal(row: JournalRow): JsonObject = JsonObject(
        "txn_id" to text(row.txnId),
        "feature_id" to text(row.featureId),
        "action_id" to text(row.actionId),
        "mechanism" to text(row.mechanism),
        "target" to text(row.target),
        "sim_id" to int(row.simId),
        "prev_value_hex" to hex(row.prevValue),
        "prev_absent" to JsonBool(row.prevAbsent),
        "new_value_hex" to hex(row.newValue),
        "readback_hex" to hex(row.readback),
        "state" to text(row.state),
        "trigger" to text(row.trigger),
        "abort_reason" to str(row.abortReason),
        "risky" to JsonBool(row.risky),
        "watchdog_until_ms" to int(row.watchdogUntilMs),
        "revert_of_txn" to str(row.revertOfTxn),
        "begun_ms" to int(row.begunMs),
        "committed_ms" to int(row.committedMs),
        "reverted_ms" to int(row.revertedMs),
    )

    /**
     * A download row. The location parts are split out so the redaction engine can round or mask
     * them: the grid box becomes four scaled integers, and a tile path `.../{z}/{x}/{y}[.ext]` becomes
     * a path template plus the integers `tile_z`, `tile_x` and `tile_y`. See [LocationFields].
     */
    fun download(row: DownloadRow): JsonObject {
        val tile = TilePath.parse(row.path)
        val box = row.regionBox?.let { GridBoxE7.parse(it) }
        val boxState = when {
            row.regionBox == null -> REGION_BOX_ABSENT
            box == null -> REGION_BOX_UNREADABLE
            else -> REGION_BOX_OK
        }
        return JsonObject(
            "id" to int(row.id),
            "ts_ms" to int(row.tsMs),
            "job_id" to text(row.jobId),
            "purpose" to text(row.purpose),
            "host" to text(row.host),
            "path" to text(tile?.template ?: row.path),
            "tile_z" to int(tile?.z),
            "tile_x" to int(tile?.x),
            "tile_y" to int(tile?.y),
            "method" to text(row.method),
            "bytes_in" to int(row.bytesIn),
            "bytes_out" to int(row.bytesOut),
            "status" to int(row.status?.toLong()),
            "duration_ms" to int(row.durationMs),
            "region_box" to (box?.toJson() ?: JsonNull),
            "region_box_state" to JsonString(boxState),
            "blocked_reason" to str(row.blockedReason),
        )
    }

    /** The gate whose detail is a learned-2G place key. */
    val PLACE_KEY_GATE: String = GateId.TWO_G_NORMAL_HERE.id

    /** Values of the download key `region_box_state`. */
    const val REGION_BOX_ABSENT: String = "absent"
    const val REGION_BOX_OK: String = "ok"

    /** The stored box text did not hold four valid coordinates. The box is not exported. */
    const val REGION_BOX_UNREADABLE: String = "unreadable"

    /** An integer, decimal text when it is outside the exact JSON range, or null when absent. */
    fun int(value: Long?): JsonValue = when {
        value == null -> JsonNull
        value in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER -> JsonInt(value)
        else -> JsonString(value.toString())
    }

    /**
     * A store string as a JSON string. A lone UTF-16 surrogate cannot be written as canonical JSON, so
     * each one becomes U+FFFD. Every other character is kept.
     */
    fun text(value: String): JsonString {
        if (value.none { it.isSurrogate() }) return JsonString(value)
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val c = value[index]
            val next = value.getOrNull(index + 1)
            when {
                c.isHighSurrogate() && next != null && next.isLowSurrogate() -> {
                    out.append(c).append(next)
                    index++
                }
                c.isSurrogate() -> out.append(REPLACEMENT)
                else -> out.append(c)
            }
            index++
        }
        return JsonString(out.toString())
    }

    private fun str(value: String?): JsonValue = if (value == null) JsonNull else text(value)

    private fun hex(blob: Blob?): JsonValue = if (blob == null) JsonNull else JsonString(ChainHash.toHex(blob.toByteArray()))

    /**
     * The stored JSON text as a JSON value. Text that does not parse, that holds a number with a
     * fraction, or that holds a lone surrogate stays a string so that no evidence is lost.
     */
    private fun embeddedJson(json: String): JsonValue = try {
        JsonParser.parse(json)
    } catch (e: JsonParseException) {
        text(json)
    }

    private const val REPLACEMENT = '\uFFFD'
}
