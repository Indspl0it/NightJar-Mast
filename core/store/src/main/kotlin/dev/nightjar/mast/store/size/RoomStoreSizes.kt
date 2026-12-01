package dev.nightjar.mast.store.size

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.radio.tableChanges
import dev.nightjar.mast.store.retention.Condition
import dev.nightjar.mast.store.retention.IncidentLink
import dev.nightjar.mast.store.retention.RetentionHolds
import dev.nightjar.mast.store.retention.RetentionSql
import dev.nightjar.mast.store.retention.TableShape
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * [StoreSizes] over the encrypted store database.
 *
 * Trim:
 * - Each batch deletes at most [batchRows] rows in one transaction. Every delete is a condition on
 *   the current data, so after a process kill the next trim deletes only what is still due.
 * - Each batch waits for a new retention hold and reads the holds again, so rows that an export
 *   reads are never deleted under it.
 * - The protections are the ones of the daily retention job (pins, open incidents, holds), plus
 *   protections for saved incidents: events used as evidence of any incident, rows that belong to
 *   any incident and rows whose cell any incident names.
 * - One trim runs at a time.
 *
 * A table that the database does not have, or that has no time column, makes the call throw
 * [IllegalStateException], so the caller shows the use as not known and never as zero.
 */
@Singleton
class RoomStoreSizes internal constructor(
    private val database: () -> SupportSQLiteDatabase,
    private val holds: RetentionHolds,
    private val dispatcher: CoroutineDispatcher,
    private val batchRows: Int = DEFAULT_BATCH_ROWS,
    /** Called after each batch that deleted rows, so observers of the tables see the change. */
    private val afterBatch: () -> Unit = {},
    /** The changes of the named tables. */
    private val observe: (Set<String>) -> Flow<Unit> = { emptyFlow() },
) : StoreSizes {
    @Inject
    constructor(db: NightJarDatabase, holds: RetentionHolds) : this(
        database = { db.openHelper.writableDatabase },
        holds = holds,
        dispatcher = Dispatchers.IO,
        // The deletes run on the open helper, so Room is told to check its observed tables.
        afterBatch = { db.invalidationTracker.refreshVersionsAsync() },
        observe = db.tableChanges()::observe,
    )

    init {
        require(batchRows in 1..MAX_BATCH_ROWS) { "Batch size must be from 1 to $MAX_BATCH_ROWS rows: $batchRows" }
    }

    private val trimMutex = Mutex()

    override fun changes(tables: List<String>): Flow<Unit> =
        observe(RecorderTables.resolve(tables).map { it.name }.toSet())

    override suspend fun usage(tables: List<String>): TableUsage {
        val resolved = RecorderTables.resolve(tables)
        return withContext(dispatcher) {
            val db = database()
            combine(resolved.map { usageOf(db, it) })
        }
    }

    override suspend fun report(): StoreSizeReport = withContext(dispatcher) {
        val db = database()
        StoreSizeReport(RecorderTables.ALL.associate { it.name to usageOf(db, it) })
    }

    override suspend fun pinnedBytes(): Long = withContext(dispatcher) {
        val db = database()
        var total = 0L
        for (table in RecorderTables.ALL) {
            val shape = shapeOf(db, table)
            total = total.saturatingPlus(sumBytes(db, shape, RetentionSql.pinned(shape, table.timeColumn)))
        }
        val frames = checkNotNull(TableShape.read(db, RAW_FRAMES)) { "The database has no table $RAW_FRAMES" }
        total.saturatingPlus(sumBytes(db, frames, "1"))
    }

    /** The bytes of the rows of [shape] that match [condition]. */
    private fun sumBytes(db: SupportSQLiteDatabase, shape: TableShape, condition: String): Long {
        val sql = "SELECT COALESCE(SUM(${shape.bytesExpr}), 0) FROM `${shape.name}` AS t WHERE $condition"
        return db.query(sql).use { cursor ->
            check(cursor.moveToFirst()) { "No size row for ${shape.name}" }
            cursor.getLong(0).coerceAtLeast(0L)
        }
    }

    override suspend fun trimOldestUnpinned(tables: List<String>, bytesToFree: Long): Long {
        val resolved = RecorderTables.resolve(tables)
        if (bytesToFree <= 0L || resolved.isEmpty()) return 0L
        return trimMutex.withLock {
            withContext(dispatcher) {
                val db = database()
                val targets = resolved.map { Target(it, shapeOf(db, it)) }
                var freed = 0L
                for (group in targets.groupBy { it.table.priority }.toSortedMap().values) {
                    while (freed < bytesToFree) {
                        currentCoroutineContext().ensureActive()
                        val batch = holds.duringBatch { deleteBatch(db, group, bytesToFree - freed) }
                        if (batch.rows == 0) break
                        freed = freed.saturatingPlus(batch.bytes)
                        afterBatch()
                    }
                    if (freed >= bytesToFree) break
                }
                freed
            }
        }
    }

    /** A table to trim, with its columns. */
    private class Target(val table: RecorderTables.Table, val shape: TableShape)

    /** One row that may be deleted. */
    private class Candidate(val target: Target, val rowId: Long, val timeMs: Long, val bytes: Long)

    private class Batch(val rows: Int, val bytes: Long)

    /**
     * Deletes, in one transaction, the oldest rows of [group] that may be deleted, up to [batchRows]
     * rows and no more than needed for [bytesWanted].
     */
    private fun deleteBatch(db: SupportSQLiteDatabase, group: List<Target>, bytesWanted: Long): Batch {
        db.beginTransaction()
        try {
            val ranges = holds.activeRanges()
            val candidates = group.flatMap { candidatesOf(db, it, ranges) }
                .sortedWith(compareBy<Candidate> { it.timeMs }.thenBy { it.target.table.name }.thenBy { it.rowId })
            val chosen = ArrayList<Candidate>()
            var bytes = 0L
            for (candidate in candidates) {
                if (chosen.size >= batchRows || bytes >= bytesWanted) break
                chosen += candidate
                bytes = bytes.saturatingPlus(candidate.bytes)
            }
            for ((target, rows) in chosen.groupBy { it.target }) {
                val placeholders = rows.joinToString(",") { "?" }
                val sql = "DELETE FROM `${target.table.name}` WHERE rowid IN ($placeholders)"
                db.compileStatement(sql).use { statement ->
                    rows.forEachIndexed { index, row -> statement.bindLong(index + 1, row.rowId) }
                    statement.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
            return Batch(chosen.size, bytes)
        } finally {
            db.endTransaction()
        }
    }

    /** The oldest [batchRows] rows of [target] that may be deleted, oldest first. */
    private fun candidatesOf(db: SupportSQLiteDatabase, target: Target, holdRanges: List<LongRange>): List<Candidate> {
        val time = target.table.timeColumn
        val condition = protections(target.shape, time, holdRanges)
        val sql = "SELECT t.rowid, t.`$time`, ${target.shape.bytesExpr} FROM `${target.table.name}` AS t " +
            "WHERE ${condition.sql} ORDER BY t.`$time`, t.rowid LIMIT $batchRows"
        return db.query(sql, condition.args.toTypedArray()).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(Candidate(target, cursor.getLong(0), cursor.getLong(1), cursor.getLong(2).coerceAtLeast(0L)))
                }
            }
        }
    }

    /** The condition that a row of [shape] may be deleted by the trim. */
    private fun protections(shape: TableShape, timeColumn: String, holdRanges: List<LongRange>): Condition {
        val link = RetentionSql.linkFor(shape, keepsIncidentLinked = true) ?: IncidentLink.NONE
        var condition = RetentionSql.deletable(shape, timeColumn, pinAware = true, link = link, holds = holdRanges)
        if (shape.hasIncident) condition += Condition("t.`incident_id` IS NULL", emptyList())
        if (shape.name == RetentionSql.EVENTS) {
            condition += Condition(
                "NOT EXISTS (SELECT 1 FROM finding_evidence fe WHERE fe.event_id = t.`id`)",
                emptyList(),
            )
        }
        return condition
    }

    private fun usageOf(db: SupportSQLiteDatabase, table: RecorderTables.Table): TableUsage {
        val shape = shapeOf(db, table)
        val sql = "SELECT COALESCE(SUM(${shape.bytesExpr}), 0), MIN(t.`${table.timeColumn}`) " +
            "FROM `${table.name}` AS t"
        return db.query(sql).use { cursor ->
            check(cursor.moveToFirst()) { "No size row for ${table.name}" }
            TableUsage(
                bytes = cursor.getLong(0).coerceAtLeast(0L),
                oldestMs = if (cursor.isNull(1)) null else cursor.getLong(1),
            )
        }
    }

    private fun shapeOf(db: SupportSQLiteDatabase, table: RecorderTables.Table): TableShape {
        val shape = checkNotNull(TableShape.read(db, table.name)) { "The database has no table ${table.name}" }
        check(table.timeColumn in shape.columns) { "The table ${table.name} has no column ${table.timeColumn}" }
        return shape
    }

    private fun combine(usages: List<TableUsage>): TableUsage = TableUsage(
        bytes = usages.fold(0L) { sum, usage -> sum.saturatingPlus(usage.bytes) },
        oldestMs = usages.mapNotNull { it.oldestMs }.minOrNull(),
    )

    companion object {
        /** Rows per trim batch by default. */
        const val DEFAULT_BATCH_ROWS: Int = 500

        /** The most rows in one batch. It also bounds the arguments of one delete statement. */
        const val MAX_BATCH_ROWS: Int = 900

        /** The raw frames of incident snapshots. All of them count as pinned data. */
        private const val RAW_FRAMES = "raw_frames"
    }
}
