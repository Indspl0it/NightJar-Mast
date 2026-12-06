package dev.nightjar.mast.store.retention

import android.database.SQLException
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFolds
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.RetentionRule
import dev.nightjar.mast.store.db.SchemaRetention
import dev.nightjar.mast.store.db.TableRetention
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/**
 * Applies the retention rules to the store database.
 *
 * What it deletes:
 * - For each rule with a finite window: the rows older than the window.
 * - For each rule with a size cap: the oldest rows until the rows that may be deleted are under the
 *   cap. Kept rows do not count toward the cap.
 * - Each closed Info incident that never rose above info and that nobody opened, judged or pinned,
 *   [SchemaRetention.INFO_DETAIL_DAYS] days after its last activity: first it joins the daily count
 *   of its day in `info_daily_counts`, then it is deleted. The daily counts follow the rule of
 *   their table (1 year).
 * - When a [StorageBudget] is set and the app data nears [TotalCap]: first the oldest capture slices
 *   of kind `qmdl`, then rows of the rule tables and other capture slices, oldest first across all
 *   of them.
 *
 * What it never deletes:
 * - A table that the schema does not age or cap ([SchemaRetention]), such as the journal, the
 *   backups, the policy tables, the desired state, the SIMs and the incidents (the closed Info
 *   incidents above are the one exception, by their own step). A rule for such a table is skipped.
 * - Rows inside a pin, events pinned to an incident and slices of an incident. A rule is pin-aware
 *   when the rule or the schema says so, and the total cap trim always is.
 * - Rows after the start of an open incident, rows that belong to an open incident and events that
 *   are evidence of an open incident, whatever the rule says.
 * - Rows inside a [RetentionHolds] range, for example the range of an export that is being written.
 * - Capture slices that are still being written, and rows whose cell an incident names when the
 *   schema keeps them.
 *
 * Crash safety: each batch deletes at most [batchRows] rows (never more than [MAX_BATCH_ROWS]) in one
 * transaction, together with the counts in `schema_meta` and the names of the capture files to
 * delete. The files are deleted after the commit, and their names leave the list only when the
 * file is gone. After a process kill or a power loss, the next run deletes the files of the list
 * first, then continues: every delete is a condition on the current data, so a second pass deletes
 * only what is still due. A run that did not end is reported as interrupted.
 *
 * Time: the run time comes from [ClockGuard], so a wall clock that jumps forward does not delete data
 * early. A rule set is read at each run, so a changed window applies at the next run.
 *
 * One run at a time: a second call while a run is in progress returns
 * [RetentionOutcome.ALREADY_RUNNING] at once.
 */
class RetentionExecutor(
    private val database: () -> SupportSQLiteDatabase,
    private val slicesDir: File,
    private val clock: RetentionClock,
    private val holds: RetentionHolds,
    private val budget: StorageBudget?,
    private val dispatcher: CoroutineDispatcher,
    private val totalCap: TotalCap = TotalCap(),
    private val batchRows: Int = MAX_BATCH_ROWS,
    /** The most names in the list of capture files to delete ([MAX_PENDING_FILES]). */
    private val maxPendingFiles: Int = MAX_PENDING_FILES,
    /** Called after each batch that deleted rows, so observers of the tables see the change. */
    private val afterBatch: () -> Unit = {},
    /** The time zone that gives the local calendar day of an Info incident when it joins a daily count. */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    init {
        require(batchRows in 1..MAX_BATCH_ROWS) { "Batch size must be from 1 to $MAX_BATCH_ROWS rows: $batchRows" }
        require(maxPendingFiles > 0) { "The file list must hold at least one name: $maxPendingFiles" }
    }

    private val runMutex = Mutex()

    /** Runs every rule of [rules] once, then the total cap trim. */
    suspend fun run(rules: Collection<RetentionRule>): RetentionReport {
        if (!runMutex.tryLock()) return RetentionReport(RetentionOutcome.ALREADY_RUNNING)
        try {
            return withContext(dispatcher) { Run(database()).execute(rules.sortedWith(RULE_ORDER)) }
        } finally {
            runMutex.unlock()
        }
    }

    /**
     * The rows and bytes that [rules] would delete now by age and by size cap. It deletes nothing.
     * The confirmation for a shorter window shows these bytes.
     */
    suspend fun preview(rules: Collection<RetentionRule>): RetentionPreview = withContext(dispatcher) {
        Run(database()).preview(rules.sortedWith(RULE_ORDER))
    }

    /** The state of the last run, for the Health screen. */
    suspend fun lastRun(): RetentionRunState = withContext(dispatcher) {
        val meta = RetentionMeta(database())
        val status = when (meta.get(RetentionMeta.STATUS)) {
            null -> RunStatus.NEVER
            STATUS_RUNNING -> if (runMutex.isLocked) RunStatus.RUNNING else RunStatus.INTERRUPTED
            STATUS_COMPLETED -> RunStatus.COMPLETED
            STATUS_INTERRUPTED -> RunStatus.INTERRUPTED
            STATUS_FAILED -> RunStatus.FAILED
            else -> RunStatus.UNKNOWN
        }
        RetentionRunState(
            status = status,
            startedMs = meta.getLong(RetentionMeta.STARTED_MS),
            finishedMs = meta.getLong(RetentionMeta.FINISHED_MS),
            deletedRows = meta.getLong(RetentionMeta.DELETED_ROWS) ?: 0,
            freedBytes = meta.getLong(RetentionMeta.FREED_BYTES) ?: 0,
        )
    }

    /**
     * One delete batch. [heldBack] is true when the batch stopped early because the list of capture
     * files to delete was full, so more rows may still be due.
     */
    private class Batch(val rows: Long, val bytes: Long, val heldBack: Boolean = false)

    /** A table that a rule or the trim deletes from, after all checks passed. */
    private class Target(
        val shape: TableShape,
        val timeColumn: String,
        val pinAware: Boolean,
        val link: IncidentLink,
        val extra: Condition? = null,
    )

    /** One incident that the quiet rule is about to end. */
    private class QuietRow(val id: Long, val kind: String, val openedMs: Long, val lastMs: Long, val foldCount: Long)

    /** The key of one row of `info_daily_counts`. */
    private data class DayKey(val day: String, val kind: String, val sims: String)

    /** The sum of the incidents that one row of `info_daily_counts` takes in. */
    private class DayTotal(var findings: Long, var startMs: Long, var endMs: Long)

    /** The state of one run. It lives on one thread of [dispatcher]. */
    private inner class Run(private val db: SupportSQLiteDatabase) {
        private val meta = RetentionMeta(db)
        private val shapes = HashMap<String, TableShape?>()
        private var deletedRows = 0L
        private var freedBytes = 0L
        private var filesDeleted = 0L
        private var unsafeNames = 0L
        private val failedFiles = LinkedHashSet<String>()

        suspend fun execute(rules: List<RetentionRule>): RetentionReport {
            val resumed = meta.get(RetentionMeta.STATUS) == STATUS_RUNNING
            val startElapsed = clock.elapsedMs()
            val wall = clock.wallMs()
            val decision = try {
                flushPendingFiles()
                decideClock(rules, wall, startElapsed)
            } catch (e: SQLException) {
                return RetentionReport(RetentionOutcome.FAILED, resumedAfterInterruption = resumed, error = e.message)
            }
            val now = decision.nowMs ?: return report(RetentionOutcome.CLOCK_INVALID, null, decision, resumed, emptyList(), null)

            val results = ArrayList<RuleResult>()
            var trim: TrimResult? = null
            try {
                meta.transaction {
                    meta.put(RetentionMeta.STATUS, STATUS_RUNNING)
                    meta.put(RetentionMeta.STARTED_MS, now.toString())
                    meta.put(RetentionMeta.DELETED_ROWS, "0")
                    meta.put(RetentionMeta.FREED_BYTES, "0")
                    meta.remove(RetentionMeta.FINISHED_MS)
                }
                for (rule in rules) results += applyRule(rule, now)
                purgeQuietIncidents(now).takeIf { it.deletedByAge > 0 || it.skipped != null }?.let { results += it }
                trim = trim(rules)
                meta.transaction {
                    meta.put(RetentionMeta.STATUS, STATUS_COMPLETED)
                    meta.put(RetentionMeta.FINISHED_MS, finishedMs(now, startElapsed).toString())
                    // The mark keeps the run time, not a wall clock that was found wrong.
                    meta.put(RetentionMeta.LAST_WALL_MS, now.toString())
                    meta.put(RetentionMeta.LAST_ELAPSED_MS, startElapsed.toString())
                }
                return report(RetentionOutcome.COMPLETED, now, decision, resumed, results, trim)
            } catch (e: CancellationException) {
                endQuietly(STATUS_INTERRUPTED, now, startElapsed)
                throw e
            } catch (e: SQLException) {
                endQuietly(STATUS_FAILED, now, startElapsed)
                return report(RetentionOutcome.FAILED, now, decision, resumed, results, trim, e.message)
            } catch (e: IllegalStateException) {
                // For example a closed database.
                endQuietly(STATUS_FAILED, now, startElapsed)
                return report(RetentionOutcome.FAILED, now, decision, resumed, results, trim, e.message)
            }
        }

        fun preview(rules: List<RetentionRule>): RetentionPreview {
            val decision = decideClock(rules, clock.wallMs(), clock.elapsedMs())
            val now = decision.nowMs ?: return RetentionPreview(0, 0, emptyList(), null)
            val holdRanges = holds.activeRanges()
            val results = rules.map { rule ->
                val (target, skip) = targetFor(rule)
                if (target == null) return@map RuleResult(rule.table, rule.timeColumn, skipped = skip)
                val base = deletable(target, holdRanges)
                var ageRows = 0L
                var ageBytes = 0L
                if (rule.window.isFinite()) {
                    val aged = base + RetentionSql.olderThan(rule.timeColumn, rule.cutoffMs(now))
                    db.query(
                        "SELECT COUNT(*), COALESCE(SUM(${target.shape.bytesExpr}), 0) FROM `${target.shape.name}` t WHERE ${aged.sql}",
                        aged.args.toTypedArray(),
                    ).use { c ->
                        if (c.moveToFirst()) {
                            ageRows = c.getLong(0)
                            ageBytes = c.getLong(1)
                        }
                        Unit
                    }
                }
                var capRows = 0L
                var capBytes = 0L
                val cap = rule.capBytes
                if (cap != null) {
                    // The rows that stay after the age step, oldest first, until the rest fits the cap.
                    val kept = if (rule.window.isFinite()) {
                        base + Condition("NOT (t.`${rule.timeColumn}` < ?)", listOf(rule.cutoffMs(now)))
                    } else {
                        base
                    }
                    var over = sumBytes(target.shape, kept) - cap
                    db.query(
                        "SELECT ${target.shape.bytesExpr} FROM `${target.shape.name}` t WHERE ${kept.sql} " +
                            "ORDER BY t.`${rule.timeColumn}`, t.rowid LIMIT ?",
                        (kept.args + MAX_PREVIEW_ROWS).toTypedArray(),
                    ).use { c ->
                        while (over > 0 && c.moveToNext()) {
                            val bytes = c.getLong(0)
                            capRows++
                            capBytes = saturatingAdd(capBytes, bytes)
                            over -= bytes
                        }
                    }
                }
                RuleResult(rule.table, rule.timeColumn, ageRows, capRows, saturatingAdd(ageBytes, capBytes))
            }
            return RetentionPreview(
                rows = results.sumOf { it.deletedByAge + it.deletedByCap },
                bytes = results.fold(0L) { sum, r -> saturatingAdd(sum, r.freedBytes) },
                rules = results,
                nowMs = now,
            )
        }

        // ---- Clock --------------------------------------------------------------------------

        private fun decideClock(rules: List<RetentionRule>, wall: Long, elapsed: Long): ClockDecision {
            val lastWall = meta.getLong(RetentionMeta.LAST_WALL_MS)
            val lastElapsed = meta.getLong(RetentionMeta.LAST_ELAPSED_MS)
            val mark = if (lastWall != null && lastElapsed != null) ClockMark(lastWall, lastElapsed) else null
            val newest = if (ClockGuard.sameBoot(mark, elapsed)) null else newestDataMs(rules)
            return ClockGuard.decide(wall, elapsed, mark, newest)
        }

        /** The newest time in the tables of [rules], or null when they hold no rows. */
        private fun newestDataMs(rules: List<RetentionRule>): Long? {
            var newest: Long? = null
            for (rule in rules.distinctBy { it.table to it.timeColumn }) {
                val shape = shape(rule.table) ?: continue
                if (rule.timeColumn !in shape.columns) continue
                val value = db.query("SELECT MAX(`${rule.timeColumn}`) FROM `${rule.table}`").use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
                } ?: continue
                newest = maxOf(newest ?: value, value)
            }
            return newest
        }

        private fun finishedMs(now: Long, startElapsed: Long): Long {
            val spent = (clock.elapsedMs() - startElapsed).coerceAtLeast(0)
            return saturatingAdd(now, spent)
        }

        // ---- Rules --------------------------------------------------------------------------

        /** The target of [rule], or null and the reason when the rule cannot run. */
        private fun targetFor(rule: RetentionRule): Pair<Target?, SkipReason?> {
            val (schemaPinAware, linked) = when (val schema = SchemaRetention.byTable[rule.table]) {
                is TableRetention.Window -> schema.pinAware to schema.keepsIncidentLinked
                is TableRetention.SizeCap -> schema.pinAware to false
                else -> return null to SkipReason.NOT_RETAINED_BY_SCHEMA
            }
            val shape = shape(rule.table) ?: return null to SkipReason.TABLE_MISSING
            if (rule.timeColumn !in shape.columns) return null to SkipReason.TIME_COLUMN_MISSING
            val link = RetentionSql.linkFor(shape, linked) ?: return null to SkipReason.INCIDENT_LINK_UNKNOWN
            return Target(shape, rule.timeColumn, rule.pinAware || schemaPinAware, link) to null
        }

        private suspend fun applyRule(rule: RetentionRule, now: Long): RuleResult {
            val (target, skip) = targetFor(rule)
            if (target == null) return RuleResult(rule.table, rule.timeColumn, skipped = skip)
            var byAge = 0L
            var byCap = 0L
            var bytes = 0L
            if (rule.window.isFinite()) {
                val aged = Target(target.shape, target.timeColumn, target.pinAware, target.link,
                    RetentionSql.olderThan(rule.timeColumn, rule.cutoffMs(now)))
                var guard = 0
                while (guard++ < MAX_BATCHES_PER_STEP) {
                    val batch = deleteBatch(aged, batchRows, null)
                    byAge += batch.rows
                    bytes = saturatingAdd(bytes, batch.bytes)
                    // A batch cut short by a full file list leaves due rows: go on while it deletes some.
                    if (batch.rows == 0L || (batch.rows < batchRows && !batch.heldBack)) break
                }
            }
            val cap = rule.capBytes
            if (cap != null) {
                var over = sumBytes(target.shape, deletable(target, holds.activeRanges())) - cap
                var guard = 0
                while (over > 0 && guard++ < MAX_BATCHES_PER_STEP) {
                    val batch = deleteBatch(target, batchRows, over)
                    if (batch.rows == 0L) break
                    byCap += batch.rows
                    bytes = saturatingAdd(bytes, batch.bytes)
                    over -= batch.bytes
                }
            }
            return RuleResult(rule.table, rule.timeColumn, byAge, byCap, bytes)
        }

        // ---- Quiet incidents ----------------------------------------------------------------

        /**
         * Ends the full detail of the closed incidents that never rose above info, that the user never
         * opened, never gave a verdict and never pinned, and that saw no activity for
         * [SchemaRetention.INFO_DETAIL_DAYS] days.
         *
         * Each such incident is first added to its row of `info_daily_counts` (one row for each local
         * day, incident type and SIM set), then deleted. The add and the delete commit in one
         * transaction, so a process kill or a power loss never loses a count and never counts an
         * incident twice. The findings, links and evidence go with the incident (the foreign keys
         * cascade). Events and raw rows age by their own rules. An open incident stays: the correlator
         * still holds its ID and adds rows to it. An incident that a hold or a pin overlaps stays.
         * An incident of a type that this app does not know is deleted without a count.
         *
         * Without the count table or the SIM tables the count could not be kept, so nothing is deleted.
         */
        private suspend fun purgeQuietIncidents(now: Long): RuleResult {
            val shape = shape(INCIDENTS) ?: return RuleResult(INCIDENTS, LAST_MS, skipped = SkipReason.TABLE_MISSING)
            if (!shape.columns.containsAll(QUIET_COLUMNS)) {
                return RuleResult(INCIDENTS, LAST_MS, skipped = SkipReason.TIME_COLUMN_MISSING)
            }
            if (shape(INFO_DAILY_COUNTS) == null || shape(INCIDENT_SIMS) == null || shape(SIMS) == null) {
                return RuleResult(INCIDENTS, LAST_MS, skipped = SkipReason.TABLE_MISSING)
            }
            val cutoff = now - SchemaRetention.INFO_DETAIL_DAYS * MS_PER_DAY
            var total = 0L
            var guard = 0
            while (guard++ < MAX_BATCHES_PER_STEP) {
                currentCoroutineContext().ensureActive()
                val removed = holds.duringBatch {
                    val ranges = holds.activeRanges()
                    val args = ArrayList<Any?>()
                    args += cutoff
                    val held = ranges.joinToString("") { " AND NOT (i.last_ms >= ? AND i.opened_ms <= ?)" }
                    for (range in ranges) {
                        args += range.first
                        args += range.last
                    }
                    args += batchRows
                    val zoneId = zone()
                    meta.transaction {
                        val batch = readQuietBatch(args, held)
                        if (batch.isEmpty()) {
                            0L
                        } else {
                            addToDailyCounts(batch, zoneId)
                            deleteIncidents(batch.map { it.id })
                            meta.add(RetentionMeta.DELETED_ROWS, batch.size.toLong())
                            batch.size.toLong()
                        }
                    }
                }
                deletedRows += removed
                total += removed
                if (removed > 0) afterBatch()
                if (removed < batchRows) break
            }
            return RuleResult(INCIDENTS, LAST_MS, deletedByAge = total)
        }

        /** The next batch of quiet incidents, oldest first. [held] is the SQL for the held ranges. */
        private fun readQuietBatch(args: List<Any?>, held: String): List<QuietRow> {
            val sql = "SELECT i.id, i.kind, i.opened_ms, i.last_ms, i.fold_count FROM incidents i " +
                "WHERE i.verdict_max = 0 AND i.reviewed_ms IS NULL AND i.user_verdict IS NULL " +
                "AND i.state <> '${IncidentState.OPEN}' " +
                "AND i.last_ms < ? " +
                "AND NOT EXISTS (SELECT 1 FROM pinned_events pe WHERE pe.incident_id = i.id) " +
                "AND NOT EXISTS (SELECT 1 FROM pins p WHERE p.from_ms <= i.last_ms AND p.to_ms >= i.opened_ms)" +
                "$held ORDER BY i.last_ms, i.id LIMIT ?"
            val rows = ArrayList<QuietRow>()
            db.query(sql, args.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    rows += QuietRow(
                        id = cursor.getLong(0),
                        kind = cursor.getString(1),
                        openedMs = cursor.getLong(2),
                        lastMs = cursor.getLong(3),
                        foldCount = cursor.getLong(4),
                    )
                }
            }
            return rows
        }

        /**
         * Adds [batch] to `info_daily_counts`. The day is the local day of the start of the incident
         * in [zoneId]. Runs inside the caller's transaction.
         */
        private fun addToDailyCounts(batch: List<QuietRow>, zoneId: ZoneId) {
            val simsOf = simSlotsOf(batch.map { it.id })
            val totals = LinkedHashMap<DayKey, DayTotal>()
            for (row in batch) {
                if (IncidentType.fromKey(row.kind) == null) continue
                val opened = row.openedMs.coerceAtLeast(0L)
                val key = DayKey(
                    day = InfoFolds.dayOf(opened, zoneId).toString(),
                    kind = row.kind,
                    sims = simsOf[row.id].orEmpty(),
                )
                val total = totals.getOrPut(key) { DayTotal(0L, Long.MAX_VALUE, Long.MIN_VALUE) }
                total.findings = saturatingAdd(total.findings, row.foldCount.coerceAtLeast(1L))
                total.startMs = minOf(total.startMs, opened)
                total.endMs = maxOf(total.endMs, row.lastMs.coerceAtLeast(opened))
            }
            for ((key, total) in totals) mergeDailyCount(key, total)
        }

        /** Joins [total] with the stored row of [key], or inserts the row. */
        private fun mergeDailyCount(key: DayKey, total: DayTotal) {
            var findings = total.findings
            var startMs = total.startMs
            var endMs = total.endMs
            db.query(
                "SELECT finding_count, start_ms, end_ms FROM info_daily_counts WHERE day = ? AND kind = ? AND sims = ?",
                arrayOf<Any?>(key.day, key.kind, key.sims),
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    findings = saturatingAdd(findings, cursor.getLong(0))
                    startMs = minOf(startMs, cursor.getLong(1))
                    endMs = maxOf(endMs, cursor.getLong(2))
                }
            }
            db.execSQL(
                "INSERT OR REPLACE INTO info_daily_counts (day, kind, sims, finding_count, start_ms, end_ms) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(key.day, key.kind, key.sims, findings, startMs, endMs),
            )
        }

        /**
         * The SIM set of each incident of [ids] as stored text: the slot numbers in ascending order,
         * joined by commas. An incident with no SIM of a known slot has no entry: it is device-wide.
         */
        private fun simSlotsOf(ids: List<Long>): Map<Long, String> {
            val slots = HashMap<Long, MutableSet<Int>>()
            for (chunk in ids.chunked(MAX_SQL_ARGS)) {
                val marks = chunk.joinToString(",") { "?" }
                db.query(
                    "SELECT x.incident_id, s.slot FROM incident_sims x JOIN sims s ON s.id = x.sim_id " +
                        "WHERE s.slot IS NOT NULL AND x.incident_id IN ($marks)",
                    chunk.toTypedArray<Any?>(),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        slots.getOrPut(cursor.getLong(0)) { java.util.TreeSet() } += cursor.getInt(1)
                    }
                }
            }
            return slots.mapValues { (_, set) -> set.filter { it >= 0 }.joinToString(",") }
        }

        /** Deletes the incidents of [ids] with their children (the foreign keys cascade). */
        private fun deleteIncidents(ids: List<Long>) {
            for (chunk in ids.chunked(MAX_SQL_ARGS)) {
                val marks = chunk.joinToString(",") { "?" }
                db.execSQL("DELETE FROM incidents WHERE id IN ($marks)", chunk.toTypedArray<Any?>())
            }
        }

        // ---- Total cap ----------------------------------------------------------------------

        private suspend fun trim(rules: List<RetentionRule>): TrimResult {
            val budget = budget ?: return TrimResult(TrimStatus.NOT_CONFIGURED)
            val used = budget.usedBytes() ?: return TrimResult(TrimStatus.USAGE_UNKNOWN)
            if (used < totalCap.startBytes) return TrimResult(TrimStatus.BELOW_START, used)
            var over = used - totalCap.targetBytes
            var slices = 0L
            var others = 0L
            var freed = 0L

            val sliceTarget = sliceTarget(RetentionSql.sliceKind(QMDL))
            if (sliceTarget != null) {
                var guard = 0
                while (over > 0 && guard++ < MAX_BATCHES_PER_STEP) {
                    val batch = deleteBatch(sliceTarget, batchRows, over)
                    if (batch.rows == 0L) break
                    slices += batch.rows
                    freed = saturatingAdd(freed, batch.bytes)
                    over -= batch.bytes
                }
            }

            val candidates = ArrayList<Target>()
            for (rule in rules.distinctBy { it.table }) {
                val target = targetFor(rule).first ?: continue
                // The trim always keeps pinned rows.
                candidates += Target(target.shape, target.timeColumn, true, target.link)
            }
            if (candidates.none { it.shape.name == RetentionSql.SLICES }) {
                sliceTarget(RetentionSql.sliceKindNot(QMDL))?.let { candidates += it }
            }
            var guard = 0
            while (over > 0 && candidates.isNotEmpty() && guard++ < MAX_BATCHES_PER_STEP) {
                currentCoroutineContext().ensureActive()
                val holdRanges = holds.activeRanges()
                val oldest = candidates.mapNotNull { target -> oldestMs(target, holdRanges)?.let { target to it } }
                if (oldest.isEmpty()) break
                val (pick, _) = oldest.minWith(compareBy<Pair<Target, Long>> { it.second }.thenBy { it.first.shape.name })
                val batch = deleteBatch(pick, minOf(batchRows, TRIM_BATCH_ROWS), over)
                if (batch.rows == 0L) {
                    candidates.remove(pick)
                    continue
                }
                if (pick.shape.name == RetentionSql.SLICES) slices += batch.rows else others += batch.rows
                freed = saturatingAdd(freed, batch.bytes)
                over -= batch.bytes
            }
            return TrimResult(
                status = if (over <= 0) TrimStatus.REACHED_TARGET else TrimStatus.NOTHING_LEFT,
                usedBytes = used,
                deletedCaptureSlices = slices,
                deletedOtherRows = others,
                freedBytes = freed,
            )
        }

        /** Capture slices that the trim may delete, or null when the schema or the table does not allow it. */
        private fun sliceTarget(kind: Condition): Target? {
            if (SchemaRetention.byTable[RetentionSql.SLICES] !is TableRetention.SizeCap) return null
            val shape = shape(RetentionSql.SLICES) ?: return null
            if ("kind" !in shape.columns) return null
            val time = listOf("created_ms", "from_ms").firstOrNull { it in shape.columns } ?: return null
            return Target(shape, time, true, IncidentLink.NONE, kind)
        }

        private fun oldestMs(target: Target, holdRanges: List<LongRange>): Long? {
            val cond = deletable(target, holdRanges)
            return db.query(
                "SELECT MIN(t.`${target.timeColumn}`) FROM `${target.shape.name}` t WHERE ${cond.sql}",
                cond.args.toTypedArray(),
            ).use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        }

        // ---- Batches ------------------------------------------------------------------------

        private fun deletable(target: Target, holdRanges: List<LongRange>): Condition {
            val base = RetentionSql.deletable(target.shape, target.timeColumn, target.pinAware, target.link, holdRanges)
            return if (target.extra == null) base else base + target.extra
        }

        private fun sumBytes(shape: TableShape, cond: Condition): Long =
            db.query("SELECT COALESCE(SUM(${shape.bytesExpr}), 0) FROM `${shape.name}` t WHERE ${cond.sql}", cond.args.toTypedArray())
                .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

        /**
         * Deletes up to [limit] of the oldest rows of [target] in one transaction. With
         * [stopAfterBytes], it stops after the row that brings the bytes to that value. The holds
         * are read inside the batch, so a hold made before the batch protects its rows.
         */
        private suspend fun deleteBatch(target: Target, limit: Int, stopAfterBytes: Long?): Batch {
            currentCoroutineContext().ensureActive()
            val batch = holds.duringBatch {
                val cond = deletable(target, holds.activeRanges())
                val shape = target.shape
                val withFile = shape.name == RetentionSql.SLICES && FILE_NAME in shape.columns
                val select = "SELECT t.rowid, ${shape.bytesExpr}${if (withFile) ", t.`$FILE_NAME`" else ""} " +
                    "FROM `${shape.name}` t WHERE ${cond.sql} ORDER BY t.`${target.timeColumn}`, t.rowid LIMIT ?"
                meta.transaction {
                    val ids = ArrayList<Long>()
                    val names = ArrayList<String>()
                    var bytes = 0L
                    // A capture file name leaves the list only when its file is deleted. When the
                    // list is full of files that cannot be deleted now, the rows that name a file
                    // stay, so no file loses its last reference and the list stays bounded.
                    val pending = if (withFile) pendingFiles() else emptyList()
                    val room = (maxPendingFiles - pending.size).coerceAtLeast(0)
                    var unsafeInBatch = 0L
                    var heldBack = false
                    db.query(select, (cond.args + limit).toTypedArray()).use { c ->
                        while (c.moveToNext()) {
                            val name = if (withFile && !c.isNull(2)) c.getString(2) else null
                            val plain = name != null && isPlainFileName(name)
                            if (plain && names.size >= room) {
                                heldBack = true
                                break
                            }
                            ids += c.getLong(0)
                            bytes = saturatingAdd(bytes, c.getLong(1))
                            if (name != null) {
                                if (plain) names += name else unsafeInBatch++
                            }
                            if (stopAfterBytes != null && bytes >= stopAfterBytes) break
                        }
                    }
                    unsafeNames += unsafeInBatch
                    if (ids.isEmpty()) return@transaction Batch(0, 0, heldBack)
                    for (chunk in ids.chunked(MAX_SQL_ARGS)) {
                        val marks = chunk.joinToString(",") { "?" }
                        db.execSQL("DELETE FROM `${shape.name}` WHERE rowid IN ($marks)", chunk.toTypedArray<Any?>())
                    }
                    if (names.isNotEmpty()) {
                        meta.put(RetentionMeta.PENDING_FILES, (pending + names).joinToString("\n"))
                    }
                    meta.add(RetentionMeta.DELETED_ROWS, ids.size.toLong())
                    meta.add(RetentionMeta.FREED_BYTES, bytes)
                    Batch(ids.size.toLong(), bytes, heldBack)
                }
            }
            deletedRows += batch.rows
            freedBytes = saturatingAdd(freedBytes, batch.bytes)
            if (batch.rows > 0) {
                flushPendingFiles()
                afterBatch()
            }
            return batch
        }

        // ---- Files --------------------------------------------------------------------------

        private fun pendingFiles(): List<String> =
            meta.get(RetentionMeta.PENDING_FILES)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

        /**
         * Deletes the capture files of the list. A file that is gone counts as deleted when this run
         * deleted it. A file that cannot be deleted stays in the list and is tried again at the next
         * run, not again in this run.
         */
        private fun flushPendingFiles() {
            val pending = pendingFiles()
            if (pending.isEmpty()) return
            val keep = ArrayList<String>()
            for (name in pending) {
                if (!isPlainFileName(name)) {
                    unsafeNames++
                    continue
                }
                if (name in failedFiles) {
                    keep += name
                    continue
                }
                val file = File(slicesDir, name)
                when {
                    !file.exists() -> Unit
                    file.delete() -> filesDeleted++
                    else -> {
                        failedFiles += name
                        keep += name
                    }
                }
            }
            if (keep.isEmpty()) meta.remove(RetentionMeta.PENDING_FILES) else meta.put(RetentionMeta.PENDING_FILES, keep.joinToString("\n"))
        }

        // ---- Results ------------------------------------------------------------------------

        private fun shape(table: String): TableShape? = shapes.getOrPut(table) { TableShape.read(db, table) }

        /** Ends the run state after a failure or a cancel. A second failure here is not reported. */
        private fun endQuietly(status: String, now: Long, startElapsed: Long) {
            try {
                meta.transaction {
                    meta.put(RetentionMeta.STATUS, status)
                    meta.put(RetentionMeta.FINISHED_MS, finishedMs(now, startElapsed).toString())
                }
            } catch (e: SQLException) {
                // The status stays "running", which the next run reads as interrupted.
            } catch (e: IllegalStateException) {
                // Same as above: a closed database keeps the running status.
            }
        }

        private fun report(
            outcome: RetentionOutcome,
            now: Long?,
            decision: ClockDecision,
            resumed: Boolean,
            rules: List<RuleResult>,
            trim: TrimResult?,
            error: String? = null,
        ) = RetentionReport(
            outcome = outcome,
            nowMs = now,
            clockAdjustment = decision.adjustment,
            resumedAfterInterruption = resumed,
            rules = rules,
            trim = trim,
            deletedRows = deletedRows,
            freedBytes = freedBytes,
            filesDeleted = filesDeleted,
            fileDeleteFailures = failedFiles.size.toLong(),
            unsafeFileNames = unsafeNames,
            error = error,
        )
    }

    companion object {
        /** The most rows one transaction deletes. */
        const val MAX_BATCH_ROWS: Int = 5_000

        /** Rows per batch in the total cap trim, so the oldest-first order holds across tables. */
        const val TRIM_BATCH_ROWS: Int = 500

        /** A stop for every delete loop. Each batch deletes at least one row, so loops end before it. */
        const val MAX_BATCHES_PER_STEP: Int = 1_000_000

        /**
         * The most capture file names kept in the list of files to delete. A name leaves the list
         * only when its file is gone. While the list is full, capture rows that name a file are not
         * deleted, so their files keep a reference and are deleted by a later run.
         */
        const val MAX_PENDING_FILES: Int = 10_000

        private const val MAX_SQL_ARGS = 500
        private const val MAX_PREVIEW_ROWS = 10_000_000L
        private const val FILE_NAME = "file_name"
        private const val INCIDENTS = "incidents"
        private const val LAST_MS = "last_ms"
        private const val MS_PER_DAY = 24L * 60 * 60 * 1000
        private const val INFO_DAILY_COUNTS = "info_daily_counts"
        private const val INCIDENT_SIMS = "incident_sims"
        private const val SIMS = "sims"
        private val QUIET_COLUMNS = setOf(
            "id", "kind", "state", "verdict_max", "reviewed_ms", "user_verdict", "last_ms", "opened_ms", "fold_count",
        )
        private const val QMDL = "qmdl"

        internal const val STATUS_RUNNING = "running"
        internal const val STATUS_COMPLETED = "completed"
        internal const val STATUS_INTERRUPTED = "interrupted"
        internal const val STATUS_FAILED = "failed"

        private val RULE_ORDER = compareBy<RetentionRule>({ it.table }, { it.timeColumn }, { it.window }, { it.capBytes ?: -1L }, { it.pinAware })

        /** A file name with no folder part: no slash, backslash, line break or NUL, and not `.` or `..`. */
        internal fun isPlainFileName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\n' || it == '\r' || it == '\u0000' }

        private fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if ((a xor sum) and (b xor sum) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else sum
        }
    }
}
