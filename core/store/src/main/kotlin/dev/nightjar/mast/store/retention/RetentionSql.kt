package dev.nightjar.mast.store.retention

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.RawSliceState

/**
 * The columns of one table, read from the database. Only names that the database reports go into
 * SQL, and every name also passed the plain-identifier check of the rule.
 */
internal class TableShape(val name: String, val columns: Set<String>) {
    val hasSim: Boolean get() = SIM in columns
    val hasIncident: Boolean get() = INCIDENT in columns

    /** The start and end columns when each row covers a time range, else null. */
    val range: Pair<String, String>? get() = RANGES.firstOrNull { (a, b) -> a in columns && b in columns }

    /** SQL for the size of one row: the stored file size, or the length of every column. */
    val bytesExpr: String
        get() = if (SIZE in columns) {
            "COALESCE(t.`$SIZE`, 0)"
        } else {
            columns.sorted().joinToString(" + ", prefix = "(", postfix = ")") { "COALESCE(LENGTH(t.`$it`), 0)" }
        }

    companion object {
        const val SIM = "sim_id"
        const val INCIDENT = "incident_id"
        const val SIZE = "size_bytes"
        private val RANGES = listOf("from_ms" to "to_ms", "start_ms" to "end_ms")

        /** The shape of [table], or null when the table does not exist. */
        fun read(db: SupportSQLiteDatabase, table: String): TableShape? {
            val columns = LinkedHashSet<String>()
            db.query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                if (nameIndex < 0) return null
                while (cursor.moveToNext()) columns += cursor.getString(nameIndex)
            }
            return if (columns.isEmpty()) null else TableShape(table, columns)
        }
    }
}

/** How rows of a table link to incidents through their cell. */
internal enum class IncidentLink {
    /** No link check. */
    NONE,

    /** `cell_key` equals a cell key of an incident. */
    CELL_KEY,

    /** The tower numbers (`mcc`, `mnc`, `area`, `cid`) match a cell key of an incident. */
    TOWER,
}

/** A SQL condition and its arguments, in order. */
internal data class Condition(val sql: String, val args: List<Any?>) {
    operator fun plus(other: Condition): Condition = Condition("($sql) AND (${other.sql})", args + other.args)
}

/**
 * Builds the conditions that keep a row. A row passes only when every condition holds, so each
 * condition can only keep more rows, never fewer.
 */
internal object RetentionSql {

    private const val MAX_TIME = Long.MAX_VALUE

    /**
     * The rows that retention may delete from [shape] by any rule: the time is known and no
     * protection covers the row.
     *
     * Protections, in this order:
     * - With [pinAware]: no pin overlaps the row. A pin for one SIM covers rows of that SIM, rows of
     *   no SIM and rows of tables without a SIM column. An event pinned to an incident is kept, and
     *   a capture slice that belongs to an incident is kept.
     * - Always: the row is not in the context window of an open incident ([OPEN_CONTEXT_MS] from
     *   its start), and it does not belong to an open incident. An event that is evidence of a
     *   finding of an open incident is kept. A row after the window is kept only by these links:
     *   an incident that stays open for months, because it folds each repeat, does not stop the
     *   retention of everything that is newer.
     * - Always: no hold of [holds] overlaps the row.
     * - Always: a capture slice that is still being written is kept.
     * - [link]: a row whose cell an incident names is kept.
     */
    fun deletable(
        shape: TableShape,
        timeColumn: String,
        pinAware: Boolean,
        link: IncidentLink,
        holds: List<LongRange>,
    ): Condition {
        val time = "t.`$timeColumn`"
        val range = shape.range
        val start = if (range == null) time else "MIN(COALESCE(t.`${range.first}`, $time), $time)"
        val end = if (range == null) time else "MAX(COALESCE(t.`${range.second}`, $MAX_TIME), $time)"
        val parts = ArrayList<String>()
        val args = ArrayList<Any?>()
        parts += "$time IS NOT NULL"

        if (pinAware) {
            val sim = if (shape.hasSim) "(p.sim_id IS NULL OR t.`sim_id` IS NULL OR p.sim_id = t.`sim_id`)" else "1"
            parts += "NOT EXISTS (SELECT 1 FROM pins p WHERE p.from_ms <= $end AND p.to_ms >= $start AND $sim)"
            if (shape.name == EVENTS) {
                parts += "NOT EXISTS (SELECT 1 FROM pinned_events pe WHERE pe.event_id = t.`id`)"
            }
            if (shape.name == SLICES && shape.hasIncident) parts += "t.`incident_id` IS NULL"
        }

        parts += "NOT EXISTS (SELECT 1 FROM incidents oi WHERE oi.state = '$OPEN' AND oi.opened_ms <= $end " +
            "AND $start <= oi.opened_ms + $OPEN_CONTEXT_MS)"
        if (shape.hasIncident) {
            parts += "NOT EXISTS (SELECT 1 FROM incidents ii WHERE ii.id = t.`incident_id` AND ii.state = '$OPEN')"
        }
        if (shape.name == EVENTS) {
            parts += "NOT EXISTS (SELECT 1 FROM finding_evidence fe JOIN findings f ON f.id = fe.finding_id " +
                "JOIN incidents fi ON fi.id = f.incident_id WHERE fe.event_id = t.`id` AND fi.state = '$OPEN')"
        }

        for (hold in holds) {
            parts += "NOT ($end >= ? AND $start <= ?)"
            args += hold.first
            args += hold.last
        }

        if (shape.name == SLICES && "state" in shape.columns) parts += "t.`state` <> '$WRITING'"

        when (link) {
            IncidentLink.NONE -> Unit
            IncidentLink.CELL_KEY -> parts += "NOT EXISTS (SELECT 1 FROM incident_cells ic WHERE ic.cell_key = t.`cell_key`)"
            IncidentLink.TOWER -> parts += "NOT EXISTS (SELECT 1 FROM incident_cells ic WHERE " +
                "ic.cell_key LIKE ('%:' || printf('%03d', t.`mcc`) || '-' || printf('%02d', t.`mnc`) || ':' || t.`area` || ':' || t.`cid`) " +
                "OR ic.cell_key LIKE ('%:' || printf('%03d', t.`mcc`) || '-' || printf('%03d', t.`mnc`) || ':' || t.`area` || ':' || t.`cid`))"
        }
        return Condition(parts.joinToString(" AND ") { "($it)" }, args)
    }

    /**
     * The rows of [shape] that pinned data holds: a pin overlaps the row (with the SIM rule of
     * [deletable]), the event is pinned to an incident, or the row belongs to an incident. It takes
     * no arguments.
     */
    fun pinned(shape: TableShape, timeColumn: String): String {
        val time = "t.`$timeColumn`"
        val range = shape.range
        val start = if (range == null) time else "MIN(COALESCE(t.`${range.first}`, $time), $time)"
        val end = if (range == null) time else "MAX(COALESCE(t.`${range.second}`, $MAX_TIME), $time)"
        val sim = if (shape.hasSim) "(p.sim_id IS NULL OR t.`sim_id` IS NULL OR p.sim_id = t.`sim_id`)" else "1"
        val parts = ArrayList<String>()
        parts += "$time IS NOT NULL AND " +
            "EXISTS (SELECT 1 FROM pins p WHERE p.from_ms <= $end AND p.to_ms >= $start AND $sim)"
        if (shape.name == EVENTS) parts += "EXISTS (SELECT 1 FROM pinned_events pe WHERE pe.event_id = t.`id`)"
        if (shape.hasIncident) parts += "t.`incident_id` IS NOT NULL"
        return parts.joinToString(" OR ") { "($it)" }
    }

    /** Rows older than [cutoffMs] by [timeColumn]. */
    fun olderThan(timeColumn: String, cutoffMs: Long): Condition = Condition("t.`$timeColumn` < ?", listOf(cutoffMs))

    /** Capture slices of one kind. */
    fun sliceKind(kind: String): Condition = Condition("t.`kind` = ?", listOf(kind))

    /** Capture slices of every kind except one. */
    fun sliceKindNot(kind: String): Condition = Condition("t.`kind` <> ?", listOf(kind))

    /** The link check for [table], or null when the schema asks for a link the executor cannot check. */
    fun linkFor(shape: TableShape, keepsIncidentLinked: Boolean): IncidentLink? = when {
        !keepsIncidentLinked -> IncidentLink.NONE
        "cell_key" in shape.columns -> IncidentLink.CELL_KEY
        shape.columns.containsAll(TOWER_COLUMNS) -> IncidentLink.TOWER
        else -> null
    }

    /** The rows from the start of an open incident to this time later are context of the incident: 7 days. */
    private const val OPEN_CONTEXT_MS = 7L * 24 * 60 * 60 * 1000

    const val EVENTS = "events"
    const val SLICES = "raw_slices"
    private const val OPEN = IncidentState.OPEN
    private const val WRITING = RawSliceState.WRITING
    private val TOWER_COLUMNS = setOf("mcc", "mnc", "area", "cid")
}

/**
 * Retention state rows in `schema_meta`. They commit in the same transaction as the deletes they
 * count, so the counts survive a process kill and a power loss exactly as the deletes do.
 */
internal class RetentionMeta(private val db: SupportSQLiteDatabase) {

    fun get(key: String): String? =
        db.query("SELECT value FROM schema_meta WHERE `key` = ?", arrayOf<Any?>(key)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    fun getLong(key: String): Long? = get(key)?.toLongOrNull()

    fun put(key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO schema_meta (`key`, value) VALUES (?, ?)", arrayOf<Any?>(key, value))
    }

    fun add(key: String, delta: Long) {
        val current = getLong(key) ?: 0L
        val sum = if (delta > 0 && current > Long.MAX_VALUE - delta) Long.MAX_VALUE else current + delta
        put(key, sum.toString())
    }

    fun remove(key: String) {
        db.execSQL("DELETE FROM schema_meta WHERE `key` = ?", arrayOf<Any?>(key))
    }

    /** Runs [block] in one transaction. */
    fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val STATUS = "retention.status"
        const val STARTED_MS = "retention.started_ms"
        const val FINISHED_MS = "retention.finished_ms"
        const val DELETED_ROWS = "retention.deleted_rows"
        const val FREED_BYTES = "retention.freed_bytes"
        const val LAST_WALL_MS = "retention.last_wall_ms"
        const val LAST_ELAPSED_MS = "retention.last_elapsed_ms"
        const val PENDING_FILES = "retention.pending_files"
    }
}
