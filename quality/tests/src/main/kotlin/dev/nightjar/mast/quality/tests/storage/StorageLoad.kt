package dev.nightjar.mast.quality.tests.storage

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.recorder.budget.RecorderRetention
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.retention.RetentionClock

/** A clock that the load moves forward by hand. Wall time and time since boot move together. */
internal class LoadClock(private var wall: Long, private var elapsed: Long = START_ELAPSED_MS) : RetentionClock {
    override fun wallMs(): Long = wall

    override fun elapsedMs(): Long = elapsed

    /** Moves both clocks forward by [ms]. */
    fun advance(ms: Long) {
        require(ms >= 0) { "The load clock only moves forward: $ms" }
        wall += ms
        elapsed += ms
    }

    private companion object {
        const val START_ELAPSED_MS = 1_000L
    }
}

/**
 * Writes the synthetic load into the store tables with plain SQL, in transactions. Every identifier
 * is synthetic: SIM rows have a made-up hash, events carry a fixed filler payload.
 */
internal class LoadWriter(private val db: SupportSQLiteDatabase) {
    private var seq = 0L
    private val payload = ByteArray(PAYLOAD_BYTES) { (it * 31 + 7).toByte() }

    /** Adds the SIM rows [SIM_IDS] that the events point to. */
    fun sims() {
        for (id in SIM_IDS) {
            db.execSQL(
                "INSERT INTO sims (id, iccid_hash, chip_color, first_seen_ms, last_seen_ms) VALUES (?, ?, 'sim_a', 0, 0)",
                arrayOf<Any?>(id, "quality-load-sim-$id"),
            )
        }
    }

    /**
     * Writes [rows] events spread evenly over [fromMs] until [fromMs] + [spanMs], alternating
     * between the SIMs. Returns the id of the first event.
     */
    fun events(fromMs: Long, spanMs: Long, rows: Int): Long {
        require(rows in 0..MAX_ROWS_PER_CALL) { "Rows per call must be from 0 to $MAX_ROWS_PER_CALL: $rows" }
        require(spanMs > 0) { "The span must be positive: $spanMs" }
        var firstId = -1L
        val statement = db.compileStatement(
            "INSERT INTO events (boot_id, source, seq, ts_elapsed_ns, ts_ms, sim_id, confidence, backend, type, " +
                "schema_version, payload) VALUES ('quality-load', 1, ?, ?, ?, ?, 2, 'qualcomm', 7, 1, ?)",
        )
        db.beginTransaction()
        try {
            for (i in 0 until rows) {
                val ts = fromMs + spanMs * i / rows.coerceAtLeast(1)
                statement.clearBindings()
                statement.bindLong(1, seq)
                statement.bindLong(2, seq * NS_PER_EVENT)
                statement.bindLong(3, ts)
                statement.bindLong(4, SIM_IDS[(seq % SIM_IDS.size).toInt()])
                statement.bindBlob(5, payload)
                val id = statement.executeInsert()
                if (firstId < 0) firstId = id
                seq++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            statement.close()
        }
        return firstId
    }

    /** Writes one modem rate rollup row per SIM slot for each hour from [fromMs] until [toMs]. */
    fun hourlyRollups(fromMs: Long, toMs: Long) {
        val statement = db.compileStatement(
            "INSERT OR REPLACE INTO modem_rate_rollups (minute_ms, sim_id, msg_class, count, bytes) VALUES (?, ?, 'quality', 530, 64000)",
        )
        db.beginTransaction()
        try {
            var minute = fromMs - Math.floorMod(fromMs, HOUR_MS)
            while (minute < toMs) {
                for (slot in ROLLUP_SLOTS) {
                    statement.clearBindings()
                    statement.bindLong(1, minute)
                    statement.bindLong(2, slot)
                    statement.executeInsert()
                }
                minute += HOUR_MS
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            statement.close()
        }
    }

    /**
     * A closed incident at [atMs] with the window pin that the incident pinner writes (from
     * [PIN_MARGIN_MS] before to [PIN_MARGIN_MS] after) and [evidence] pinned as evidence events.
     * Returns the incident id.
     */
    fun closedIncidentWithPin(atMs: Long, evidence: List<Long>): Long {
        db.execSQL(
            "INSERT INTO incidents (kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, opened_ms, " +
                "last_ms, closed_ms, rule_version) VALUES ('forced_2g', 1, 1, 1, 'closed', 'quality-load', ?, ?, ?, '1')",
            arrayOf<Any?>(atMs, atMs, atMs),
        )
        val incident = longQuery(db, "SELECT last_insert_rowid()")
        db.execSQL(
            "INSERT INTO pins (incident_id, from_ms, to_ms, sim_id, reason, created_ms) VALUES (?, ?, ?, NULL, 'incident', ?)",
            arrayOf<Any?>(incident, atMs - PIN_MARGIN_MS, atMs + PIN_MARGIN_MS, atMs),
        )
        for (event in evidence) {
            db.execSQL("INSERT INTO pinned_events (incident_id, event_id) VALUES (?, ?)", arrayOf<Any?>(incident, event))
        }
        return incident
    }

    companion object {
        /** The payload size of one synthetic event. */
        const val PAYLOAD_BYTES: Int = 480
        const val MAX_ROWS_PER_CALL: Int = 2_000_000
        const val HOUR_MS: Long = 60L * 60 * 1_000
        const val DAY_MS: Long = 24 * HOUR_MS

        /** The margin of the incident pinner around an incident. */
        const val PIN_MARGIN_MS: Long = 10L * 60 * 1_000
        private const val NS_PER_EVENT = 1_000_000L
        val SIM_IDS: LongArray = longArrayOf(1L, 2L)
        private val ROLLUP_SLOTS = longArrayOf(0L, 1L)
    }
}

/** The store retention rules of the recorder tables at the default Keep history settings, as the app maps them. */
internal fun defaultRecorderRules(): Set<RetentionRule> =
    RecorderRetention.rules(rawDays = DEFAULT_RAW_DAYS, rollupDays = DEFAULT_ROLLUP_DAYS).mapTo(LinkedHashSet()) {
        RetentionRule(it.table, it.timeColumn, it.window, it.pinAware, it.capBytes)
    }

internal const val DEFAULT_RAW_DAYS: Int = 7
internal const val DEFAULT_ROLLUP_DAYS: Int = 90

/**
 * The size of [table] as the store measures it for a size cap: the sum of the lengths of every
 * column of every row. Returns 0 for an empty or missing table.
 */
internal fun tableBytes(db: SupportSQLiteDatabase, table: String): Long {
    require(table.matches(IDENTIFIER)) { "Not a plain table name: $table" }
    val columns = ArrayList<String>()
    db.query("PRAGMA table_info(`$table`)").use { cursor ->
        val name = cursor.getColumnIndex("name")
        while (name >= 0 && cursor.moveToNext()) columns += cursor.getString(name)
    }
    if (columns.isEmpty()) return 0L
    val sum = columns.joinToString(" + ") { "COALESCE(LENGTH(`$it`), 0)" }
    return longQuery(db, "SELECT COALESCE(SUM($sum), 0) FROM `$table`")
}

/** The first column of the first row of [sql] as a number, or 0 when there is no row or it is null. */
internal fun longQuery(db: SupportSQLiteDatabase, sql: String, vararg args: Any?): Long =
    db.query(sql, args).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L }

private val IDENTIFIER = Regex("[a-z_][a-z0-9_]*")
