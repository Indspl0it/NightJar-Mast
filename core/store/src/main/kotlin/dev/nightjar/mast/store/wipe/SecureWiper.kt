package dev.nightjar.mast.store.wipe

import android.database.SQLException
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.store.api.IncidentState
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.store.db.SchemaRetention
import dev.nightjar.mast.store.db.TableRetention
import dev.nightjar.mast.store.export.bundle.ExportFiles
import dev.nightjar.mast.store.retention.Condition
import dev.nightjar.mast.store.retention.RetentionHolds
import dev.nightjar.mast.store.retention.RetentionMeta
import dev.nightjar.mast.store.retention.RetentionSql
import dev.nightjar.mast.store.retention.TableShape
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Runs the four wipe scopes of [WipeScope].
 *
 * Every wipe first asks [authorizer] for a fresh app-lock authentication. Every scope deletes the
 * export files. A partial wipe (every scope except [WipeScope.RemoveAll]) ends with exactly one
 * `wipe_log` row; the full history wipe first deletes the older `wipe_log` rows, so its row is the
 * only one left.
 *
 * Crash safety of a partial wipe: a pending mark in `schema_meta` is written before the first
 * delete and removed in the same transaction that writes the `wipe_log` row. Rows go in batches of
 * at most [batchRows] rows per transaction. The names of capture files leave the database in the
 * same transaction as their rows, and the files are deleted after the commit. Every delete is a
 * condition on the current data, so [resumeInterrupted] runs the scope again and deletes only what
 * is still due.
 *
 * Crash safety of [WipeScope.RemoveAll]: the marker file of [storage] is written first and deleted
 * last. The keys are destroyed before any file goes, so the data is unreadable from that point on.
 * [resumeInterrupted] finishes a removal that the marker shows, without the database.
 *
 * One wipe runs at a time. Batches also wait for the retention batches, so the two never interleave.
 *
 * @property database The writable store database.
 * @property slicesDir The folder of the capture files.
 * @property ring Clears the event ring of the bridge, or null when no bridge is in this build.
 * @property afterChange Called after deletes, so observers of the tables see the change.
 * @property keyLost True while a store key is lost ([dev.nightjar.mast.store.recovery.StoreKeyLoss]).
 *   Only then may [startFresh] run.
 */
class SecureWiper(
    private val database: () -> SupportSQLiteDatabase,
    private val slicesDir: File,
    private val exports: ExportFiles,
    private val holds: RetentionHolds,
    private val authorizer: WipeAuthorizer,
    private val ring: BridgeRingClearer?,
    private val keys: KeyShredder,
    private val storage: AppStorage,
    private val clock: WipeClock,
    private val dispatcher: CoroutineDispatcher,
    private val batchRows: Int = MAX_BATCH_ROWS,
    private val afterChange: () -> Unit = {},
    private val keyLost: () -> Boolean = { false },
) {
    init {
        require(batchRows in 1..MAX_BATCH_ROWS) { "Batch size must be from 1 to $MAX_BATCH_ROWS rows: $batchRows" }
    }

    private val running = Mutex()

    /** Runs [scope] after a fresh authentication. See the class description. */
    suspend fun wipe(scope: WipeScope): WipeResult {
        if (!running.tryLock()) return WipeResult.AlreadyRunning
        try {
            if (!authorizer.authorize()) return WipeResult.NotAuthorized
            return withContext(dispatcher) { start(scope) }
        } finally {
            running.unlock()
        }
    }

    /**
     * "Start fresh" after a store key is lost: removes all NightJar data and destroys NightJar's
     * named Keystore keys, exactly as [WipeScope.RemoveAll] does. The next process makes new keys.
     *
     * It runs only while [keyLost] is true, else it returns [WipeResult.KeyNotLost] and changes
     * nothing. It asks [authorizer] like every wipe. It does not ask the enforcement journal: with
     * the key lost, the journal cannot be read, so it cannot restore any setting, and the check
     * would refuse for ever. On [WipeResult.RemovedAll] the caller must end the process.
     */
    suspend fun startFresh(): WipeResult {
        if (!running.tryLock()) return WipeResult.AlreadyRunning
        try {
            if (!keyLostNow()) return WipeResult.KeyNotLost
            if (!authorizer.authorize()) return WipeResult.NotAuthorized
            return withContext(dispatcher) {
                // The state can change while the user authenticates (an open that works ends it).
                if (keyLostNow()) removeAll(resumed = false) else WipeResult.KeyNotLost
            }
        } finally {
            running.unlock()
        }
    }

    private fun keyLostNow(): Boolean = try {
        keyLost()
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        false
    }

    /**
     * True when "Remove all NightJar data" may run: no committed enforcement change is active and no
     * transaction is still in progress. A journal that cannot be read gives false.
     */
    suspend fun canRemoveAll(): Boolean = withContext(dispatcher) { !enforcementActive() }

    /**
     * Finishes a wipe that a process stop interrupted, or returns null when none is pending. The app
     * calls it at start, before the database opens, so that an interrupted removal of all data is
     * finished first. It needs no new authentication: the user already confirmed the wipe.
     */
    suspend fun resumeInterrupted(): WipeResult? = running.withLock {
        withContext(dispatcher) {
            if (storage.marker.exists()) return@withContext removeAll(resumed = true)
            val pending = try {
                RetentionMeta(database()).get(PENDING)
            } catch (e: SQLException) {
                return@withContext WipeResult.Failed(describe(e), resumable = true)
            } catch (e: IllegalStateException) {
                return@withContext WipeResult.Failed(describe(e), resumable = true)
            } ?: return@withContext null
            val scope = parsePending(pending)
            if (scope == null) {
                // A mark that this build cannot read: nothing can finish it, so it goes.
                clearPending(writeLog = null)
                return@withContext WipeResult.Failed("an unknown wipe was pending", resumable = false)
            }
            execute(scope, resumed = true)
        }
    }

    private suspend fun start(scope: WipeScope): WipeResult {
        if (scope == WipeScope.RemoveAll) {
            return if (enforcementActive()) WipeResult.EnforcementActive else removeAll(resumed = false)
        }
        return try {
            if (scope is WipeScope.Incident) {
                when (incidentState(scope.incidentId)) {
                    null -> return WipeResult.IncidentNotFound
                    IncidentState.OPEN -> return WipeResult.IncidentOpen
                    else -> Unit
                }
            }
            val meta = RetentionMeta(database())
            holds.duringBatch { meta.transaction { meta.put(PENDING, pendingText(scope)) } }
            execute(scope, resumed = false)
        } catch (e: SQLException) {
            WipeResult.Failed(describe(e), resumable = false)
        } catch (e: IllegalStateException) {
            WipeResult.Failed(describe(e), resumable = false)
        }
    }

    // ---- Partial wipes ----------------------------------------------------------------------

    private suspend fun execute(scope: WipeScope, resumed: Boolean): WipeResult {
        val counts = Counts()
        return try {
            when (scope) {
                is WipeScope.OlderThan -> deleteOlderThan(scope.days, counts)
                is WipeScope.Incident -> deleteIncident(scope.incidentId, counts)
                WipeScope.AllHistory -> deleteAllHistory(counts)
                WipeScope.RemoveAll -> error("not a partial wipe")
            }
            flushPendingFiles(counts)
            if (scope == WipeScope.AllHistory) counts.files += sweepSlices()
            counts.files += deleteExports()
            val cleared = if (scope == WipeScope.AllHistory) clearRing() else null
            clearPending(writeLog = scope)
            val vacuumed = scope == WipeScope.AllHistory && vacuum()
            afterChange()
            WipeResult.Done(scope, counts.rows, counts.files, cleared, vacuumed, resumed)
        } catch (e: SQLException) {
            WipeResult.Failed(describe(e), resumable = true)
        } catch (e: IllegalStateException) {
            WipeResult.Failed(describe(e), resumable = true)
        }
    }

    private suspend fun deleteOlderThan(days: Int, counts: Counts) {
        val now = clock.nowMs()
        val span = days.toLong() * DAY_MS
        val cutoff = if (now < Long.MIN_VALUE + span) Long.MIN_VALUE else now - span
        for ((table, timeColumn, linked) in historyTables()) {
            val shape = TableShape.read(database(), table) ?: continue
            if (timeColumn !in shape.columns) continue
            // A link that cannot be checked keeps every row: unknown never reads as safe to delete.
            val link = RetentionSql.linkFor(shape, linked) ?: continue
            deleteBatched(shape, counts) { ranges ->
                RetentionSql.deletable(shape, timeColumn, pinAware = true, link = link, holds = ranges) +
                    RetentionSql.olderThan(timeColumn, cutoff)
            }
        }
    }

    private suspend fun deleteIncident(id: Long, counts: Counts) {
        val db = database()
        val frames = TableShape.read(db, RAW_FRAMES)
        if (frames != null) {
            // Frames inside a pin of this incident that no other pin and no open incident covers.
            deleteBatched(frames, counts) {
                Condition(
                    "EXISTS (SELECT 1 FROM pins p WHERE p.incident_id = ? AND p.from_ms <= t.`ts_ms` " +
                        "AND p.to_ms >= t.`ts_ms`) AND NOT EXISTS (SELECT 1 FROM pins o WHERE (o.incident_id IS NULL " +
                        "OR o.incident_id <> ?) AND o.from_ms <= t.`ts_ms` AND o.to_ms >= t.`ts_ms`) AND NOT EXISTS " +
                        "(SELECT 1 FROM incidents oi WHERE oi.state = ? AND oi.opened_ms <= t.`ts_ms`)",
                    listOf(id, id, IncidentState.OPEN),
                )
            }
        }
        val meta = RetentionMeta(db)
        val deleted = holds.duringBatch {
            meta.transaction {
                val names = ArrayList<String>()
                db.query("SELECT `$FILE_NAME` FROM raw_slices WHERE incident_id = ?", arrayOf<Any?>(id)).use { c ->
                    while (c.moveToNext()) if (!c.isNull(0)) names += c.getString(0)
                }
                addPendingFiles(meta, names)
                var rows = exec(db, "DELETE FROM raw_slices WHERE incident_id = ?", id)
                rows += exec(
                    db,
                    "DELETE FROM finding_evidence WHERE finding_id IN (SELECT id FROM findings WHERE incident_id = ?)",
                    id,
                )
                for (table in INCIDENT_CHILDREN) rows += exec(db, "DELETE FROM `$table` WHERE incident_id = ?", id)
                rows + exec(db, "DELETE FROM incidents WHERE id = ?", id)
            }
        }
        counts.rows += deleted
        if (deleted > 0) afterChange()
    }

    private suspend fun deleteAllHistory(counts: Counts) {
        for (table in allHistoryTables()) {
            val shape = TableShape.read(database(), table) ?: continue
            deleteBatched(shape, counts) { Condition("1", emptyList()) }
        }
        val towers = TableShape.read(database(), TOWERS)
        if (towers != null && SOURCE in towers.columns) {
            deleteBatched(towers, counts) { Condition("t.`$SOURCE` = ?", listOf(TowerRow.SOURCE_OWN)) }
        }
    }

    /**
     * Deletes the rows of [shape] that [condition] selects, at most [batchRows] per transaction. The
     * condition gets the current hold ranges of each batch.
     */
    private suspend fun deleteBatched(
        shape: TableShape,
        counts: Counts,
        condition: (List<LongRange>) -> Condition,
    ) {
        val db = database()
        val meta = RetentionMeta(db)
        val withFile = shape.name == RetentionSql.SLICES && FILE_NAME in shape.columns
        var batches = 0
        while (batches++ < MAX_BATCHES) {
            currentCoroutineContext().ensureActive()
            val rows = holds.duringBatch {
                val cond = condition(holds.activeRanges())
                val select = "SELECT t.rowid${if (withFile) ", t.`$FILE_NAME`" else ""} FROM `${shape.name}` t " +
                    "WHERE ${cond.sql} LIMIT ?"
                meta.transaction {
                    val ids = ArrayList<Long>()
                    val names = ArrayList<String>()
                    db.query(select, (cond.args + batchRows).toTypedArray()).use { c ->
                        while (c.moveToNext()) {
                            ids += c.getLong(0)
                            if (withFile && !c.isNull(1)) names += c.getString(1)
                        }
                    }
                    addPendingFiles(meta, names)
                    var deleted = 0
                    for (chunk in ids.chunked(MAX_SQL_ARGS)) {
                        val marks = chunk.joinToString(",") { "?" }
                        val sql = "DELETE FROM `${shape.name}` WHERE rowid IN ($marks)"
                        deleted += exec(db, sql, *chunk.toTypedArray())
                    }
                    ids.size to deleted
                }
            }
            counts.rows += rows.second
            if (rows.first > 0) {
                flushPendingFiles(counts)
                afterChange()
            }
            if (rows.first < batchRows) return
        }
    }

    private fun incidentState(id: Long): String? =
        database().query("SELECT state FROM incidents WHERE id = ?", arrayOf<Any?>(id)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private suspend fun clearPending(writeLog: WipeScope?) {
        val db = database()
        val meta = RetentionMeta(db)
        holds.duringBatch {
            meta.transaction {
                meta.remove(PENDING)
                meta.remove(PENDING_FILES)
                if (writeLog == WipeScope.AllHistory) exec(db, "DELETE FROM wipe_log")
                val text = writeLog?.logText
                if (text != null) exec(db, "INSERT INTO wipe_log (ts_ms, scope) VALUES (?, ?)", clock.nowMs(), text)
            }
        }
    }

    private fun vacuum(): Boolean = try {
        database().execSQL("VACUUM")
        true
    } catch (e: SQLException) {
        false
    }

    private suspend fun clearRing(): Boolean? {
        val clearer = ring ?: return null
        return try {
            clearer.clearRing()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private fun deleteExports(): Int = try {
        exports.deleteAll()
    } catch (e: SecurityException) {
        0
    }

    // ---- Capture files ----------------------------------------------------------------------

    private fun addPendingFiles(meta: RetentionMeta, names: List<String>) {
        if (names.isEmpty()) return
        meta.put(PENDING_FILES, (pendingFiles(meta) + names).joinToString("\n"))
    }

    private fun pendingFiles(meta: RetentionMeta): List<String> =
        meta.get(PENDING_FILES)?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    /** Deletes the files of the pending list. A name stays in the list only while its file remains. */
    private suspend fun flushPendingFiles(counts: Counts) {
        val meta = RetentionMeta(database())
        val names = pendingFiles(meta)
        if (names.isEmpty()) return
        val left = names.filter { name ->
            // A name that is not a plain file name never reaches the file system.
            if (!isPlainFileName(name)) return@filter false
            val file = File(slicesDir, name)
            when {
                !file.exists() -> false
                file.delete() -> {
                    counts.files++
                    false
                }
                else -> true
            }
        }
        holds.duringBatch {
            meta.transaction {
                if (left.isEmpty()) meta.remove(PENDING_FILES) else meta.put(PENDING_FILES, left.joinToString("\n"))
            }
        }
    }

    /** Deletes every regular file of [slicesDir]. Only the full history wipe calls it. */
    private fun sweepSlices(): Int =
        slicesDir.listFiles()?.count { it.isFile && isPlainFileName(it.name) && it.delete() } ?: 0

    // ---- Remove all -------------------------------------------------------------------------

    private suspend fun removeAll(resumed: Boolean): WipeResult {
        if (!resumed && !writeMarker()) {
            return WipeResult.Failed("the removal record cannot be written", resumable = false)
        }
        deleteExports()
        if (!resumed) clearRing()
        val keysDestroyed = keys.destroyKeys()
        try {
            storage.closeDatabase()
        } catch (e: RuntimeException) {
            // The files go below in any case. A database that does not close is unreadable without its key.
        }
        var leftovers = 0
        for (root in storage.roots) leftovers += deleteChildren(root, storage.keepNames, storage.marker)
        if (storage.marker.exists() && !storage.marker.delete()) leftovers++
        // The folder of the marker was kept for it. It goes too when it is empty and not a root.
        val markerDir = storage.marker.absoluteFile.parentFile
        val isRoot = storage.roots.any { it.absoluteFile == markerDir }
        if (markerDir != null && !isRoot && markerDir.listFiles()?.isEmpty() == true && !markerDir.delete()) leftovers++
        return WipeResult.RemovedAll(keysDestroyed, leftovers, resumed)
    }

    private fun writeMarker(): Boolean = try {
        storage.marker.parentFile?.mkdirs()
        storage.marker.exists() || storage.marker.createNewFile()
    } catch (e: IOException) {
        false
    } catch (e: SecurityException) {
        false
    }

    // ---- Journal ----------------------------------------------------------------------------

    /**
     * True when a transaction is still in progress, or a committed change is active: committed, not
     * itself a revert, and not reverted by a committed revert. A journal that cannot be read counts
     * as active.
     */
    private fun enforcementActive(): Boolean = try {
        database().query(
            "SELECT COUNT(*) FROM journal j WHERE j.state = ? OR (j.state = ? AND j.revert_of_txn IS NULL " +
                "AND NOT EXISTS (SELECT 1 FROM journal r WHERE r.revert_of_txn = j.txn_id AND r.state = ?))",
            arrayOf<Any?>(JournalState.BEGUN.key, JournalState.COMMITTED.key, JournalState.COMMITTED.key),
        ).use { c -> !c.moveToFirst() || c.getLong(0) > 0 }
    } catch (e: SQLException) {
        true
    } catch (e: IllegalStateException) {
        true
    }

    private class Counts {
        var rows: Long = 0
        var files: Int = 0
    }

    companion object {
        /** The most rows that one transaction deletes. */
        const val MAX_BATCH_ROWS: Int = 5_000

        /** The `schema_meta` key of the pending wipe. */
        internal const val PENDING: String = "wipe.pending"

        /** The `schema_meta` key of the capture files that are still to be deleted. */
        internal const val PENDING_FILES: String = "wipe.files"

        private const val PENDING_INCIDENT = "incident:"
        private const val DAY_MS = 24L * 60L * 60L * 1000L
        private const val MAX_SQL_ARGS = 500
        private const val MAX_BATCHES = 1_000_000
        private const val FILE_NAME = "file_name"
        private const val RAW_FRAMES = "raw_frames"
        private const val TOWERS = "towers"
        private const val SOURCE = "source"
        private val PLAIN_FILE_NAME = Regex("^[A-Za-z0-9._-]{1,128}$")

        /** The child tables of an incident, deleted with it. */
        private val INCIDENT_CHILDREN = listOf(
            "findings",
            "pinned_events",
            "pins",
            "incident_sims",
            "incident_cells",
            "incident_gates",
            "incident_actions",
        )

        /** The child rows first, so that no delete waits on a reference. */
        private val ALL_HISTORY_FIRST = listOf("finding_evidence") + INCIDENT_CHILDREN + "incidents"

        /**
         * The tables that the full history wipe keeps, because Restore everything needs them, plus
         * the public data packs. `towers` keeps the rows of public packs; `wipe_log` is emptied when
         * the wipe ends.
         */
        internal val KEPT_TABLES: Set<String> = setOf(
            "schema_meta",
            "sims",
            "journal",
            "backups",
            "policy_state",
            "policy_overrides",
            "policy_triggers",
            "desired_state",
            "data_packs",
            "tile_boxes",
            "map_regions",
            "tower_packs",
            TOWERS,
            "wipe_log",
        )

        /** The tables the full history wipe empties, child tables first. */
        internal fun allHistoryTables(): List<String> {
            val rest = SchemaRetention.byTable.keys - KEPT_TABLES - ALL_HISTORY_FIRST.toSet()
            return ALL_HISTORY_FIRST + rest.sorted()
        }

        /** The history tables that an age delete covers: every table the schema ages or caps. */
        internal fun historyTables(): List<Triple<String, String, Boolean>> =
            SchemaRetention.byTable.mapNotNull { (table, retention) ->
                when (retention) {
                    is TableRetention.Window -> Triple(table, retention.timeColumn, retention.keepsIncidentLinked)
                    is TableRetention.SizeCap -> Triple(table, SLICE_TIME_COLUMN, false)
                    else -> null
                }
            }

        private const val SLICE_TIME_COLUMN = "created_ms"

        internal fun pendingText(scope: WipeScope): String = when (scope) {
            is WipeScope.Incident -> PENDING_INCIDENT + scope.incidentId
            else -> scope.logText ?: error("Remove all keeps no pending mark")
        }

        internal fun parsePending(text: String): WipeScope? = when {
            text == WipeScope.ALL_HISTORY -> WipeScope.AllHistory
            text.startsWith(PENDING_INCIDENT) -> text.removePrefix(PENDING_INCIDENT).toLongOrNull()
                ?.let { WipeScope.Incident(it) }
            text.startsWith(WipeScope.OLDER_THAN_PREFIX) -> text.removePrefix(WipeScope.OLDER_THAN_PREFIX)
                .toIntOrNull()?.takeIf { it in 1..WipeScope.MAX_DAYS }?.let { WipeScope.OlderThan(it) }
            else -> null
        }

        internal fun isPlainFileName(name: String): Boolean =
            PLAIN_FILE_NAME.matches(name) && name != "." && name != ".."

        private fun describe(e: Exception): String = "the store failed: ${e.javaClass.simpleName}"

        private fun exec(db: SupportSQLiteDatabase, sql: String, vararg args: Any?): Int =
            db.compileStatement(sql).use { statement ->
                args.forEachIndexed { index, arg ->
                    val position = index + 1
                    when (arg) {
                        null -> statement.bindNull(position)
                        is Long -> statement.bindLong(position, arg)
                        is Int -> statement.bindLong(position, arg.toLong())
                        is String -> statement.bindString(position, arg)
                        else -> throw IllegalArgumentException("Unsupported SQL argument type")
                    }
                }
                statement.executeUpdateDelete()
            }

        /**
         * Deletes every child of [root] except the names in [keep] and the path to [marker]. Links are
         * deleted, never followed. Returns the number of files and folders that could not be deleted.
         */
        internal fun deleteChildren(root: File, keep: Set<String>, marker: File): Int {
            val children = root.listFiles() ?: return 0
            val skip = marker.absoluteFile.toPath().normalize()
            var failures = 0
            for (child in children) {
                if (child.name in keep) continue
                failures += deleteTree(child.absoluteFile.toPath().normalize(), skip)
            }
            return failures
        }

        private fun deleteTree(start: Path, skip: Path): Int {
            var failures = 0
            try {
                Files.walkFileTree(
                    start,
                    object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (file != skip && !deleteQuietly(file)) failures++
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            if (!deleteQuietly(file)) failures++
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                            if (!skip.startsWith(dir) && !deleteQuietly(dir)) failures++
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (e: IOException) {
                failures++
            } catch (e: SecurityException) {
                failures++
            }
            return failures
        }

        private fun deleteQuietly(path: Path): Boolean = try {
            Files.deleteIfExists(path)
            true
        } catch (e: IOException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }
}
