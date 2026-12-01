package dev.nightjar.mast.store.retention

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.IncidentState

/** A clock the test moves by hand. */
internal class FakeRetentionClock(var wall: Long, var elapsed: Long = 1_000) : RetentionClock {
    override fun wallMs(): Long = wall

    override fun elapsedMs(): Long = elapsed
}

/** Rows for the retention tests, written with plain SQL. Every identifier is synthetic. */
internal class RetentionFixture(private val db: SupportSQLiteDatabase) {

    private fun lastId(): Long = db.query("SELECT last_insert_rowid()").use { c ->
        c.moveToFirst()
        c.getLong(0)
    }

    fun count(table: String, where: String = "1"): Long =
        db.query("SELECT COUNT(*) FROM `$table` WHERE $where").use { c ->
            c.moveToFirst()
            c.getLong(0)
        }

    fun exists(table: String, id: Long): Boolean = count(table, "id = $id") == 1L

    fun sim(id: Long) {
        db.execSQL(
            "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms) VALUES (?, ?, 'sim_a', 0, 0)",
            arrayOf<Any?>(id, "hash-$id"),
        )
    }

    /** Next event sequence number. Events are unique per boot, source and sequence number. */
    private var nextSeq = 0L

    fun event(tsMs: Long, simId: Long? = null): Long {
        db.execSQL(
            "INSERT INTO events (boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, type, " +
                "schema_version, payload) VALUES ('b1', 1, ?, 0, ?, ?, 2, 'qualcomm', 7, 1, X'0102')",
            arrayOf<Any?>(nextSeq++, tsMs, simId),
        )
        return lastId()
    }

    fun incident(openedMs: Long, state: String = IncidentState.CLOSED): Long {
        db.execSQL(
            "INSERT INTO incidents (kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, opened_ms, " +
                "last_ms, closed_ms, rule_version) VALUES ('forced_2g', 2, 2, 2, ?, 'sig', ?, ?, ?, '1')",
            arrayOf<Any?>(state, openedMs, openedMs, if (state == IncidentState.OPEN) null else openedMs),
        )
        return lastId()
    }

    fun finding(incidentId: Long, tsMs: Long): Long {
        db.execSQL(
            "INSERT INTO findings (incident_id, analyzer_id, analyzer_version, analyzer_origin, signal_id, severity, " +
                "strength, reason_key, ts_ms, gates_evaluated) VALUES (?, 'network_downgrade', 1, 'bundled', 's', " +
                "'high', 'strong', 'r', ?, '[]')",
            arrayOf<Any?>(incidentId, tsMs),
        )
        return lastId()
    }

    fun evidence(findingId: Long, eventId: Long) {
        db.execSQL("INSERT INTO finding_evidence (finding_id, event_id, seq) VALUES (?, ?, 0)", arrayOf<Any?>(findingId, eventId))
    }

    fun pin(fromMs: Long, toMs: Long, simId: Long? = null, incidentId: Long? = null) {
        db.execSQL(
            "INSERT INTO pins (incident_id, from_ms, to_ms, sim_id, reason, created_ms) VALUES (?, ?, ?, ?, 'user', 0)",
            arrayOf<Any?>(incidentId, fromMs, toMs, simId),
        )
    }

    fun pinEvent(incidentId: Long, eventId: Long) {
        db.execSQL("INSERT INTO pinned_events (incident_id, event_id) VALUES (?, ?)", arrayOf<Any?>(incidentId, eventId))
    }

    fun slice(
        createdMs: Long,
        fileName: String,
        sizeBytes: Long = 100,
        kind: String = "qmdl",
        state: String = "complete",
        incidentId: Long? = null,
    ): Long {
        db.execSQL(
            "INSERT INTO raw_slices (kind, from_ms, to_ms, file_name, size_bytes, sha256, incident_id, reason, state, " +
                "created_ms) VALUES (?, ?, ?, ?, ?, 'aa', ?, 'on_demand', ?, ?)",
            arrayOf<Any?>(kind, createdMs, createdMs, fileName, sizeBytes, incidentId, state, createdMs),
        )
        return lastId()
    }

    fun cell(cellKey: String, lastSeenMs: Long) {
        db.execSQL(
            "INSERT INTO cells (cell_key, net_type, first_seen_ms, last_seen_ms) VALUES (?, 'lte', ?, ?)",
            arrayOf<Any?>(cellKey, lastSeenMs, lastSeenMs),
        )
    }

    fun incidentCell(incidentId: Long, cellKey: String) {
        db.execSQL("INSERT INTO incident_cells (incident_id, cell_key, role) VALUES (?, ?, 'serving')", arrayOf<Any?>(incidentId, cellKey))
    }

    fun tower(mcc: Int, mnc: Int, area: Long, cid: Long, lastSeenMs: Long): Long {
        db.execSQL(
            "INSERT INTO towers (source, radio, mcc, mnc, area, cid, last_seen_ms) VALUES ('own', 'lte', ?, ?, ?, ?, ?)",
            arrayOf<Any?>(mcc, mnc, area, cid, lastSeenMs),
        )
        return lastId()
    }

    fun journal(txn: String, begunMs: Long) {
        db.execSQL(
            "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, `trigger`, begun_ms) " +
                "VALUES (?, 'block_2g', 'set_pref', 'framework', 'preferred_network', 'committed', 'preset', ?)",
            arrayOf<Any?>(txn, begunMs),
        )
    }

    fun meta(key: String): String? = RetentionMeta(db).get(key)

    fun putMeta(key: String, value: String) = RetentionMeta(db).put(key, value)

    companion object {
        const val DAY: Long = 24L * 60 * 60 * 1000
        const val NOW: Long = 1_000L * DAY
    }
}
