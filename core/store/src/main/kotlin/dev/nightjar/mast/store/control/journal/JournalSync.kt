package dev.nightjar.mast.store.control.journal

import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Makes the journal writes that are committed so far durable on disk. */
fun interface JournalSync {
    /** Returns true when every committed write is on disk. It never returns true on a guess. */
    suspend fun sync(): Boolean
}

/**
 * Syncs through a full write-ahead-log checkpoint.
 *
 * The store runs SQLite in write-ahead-log mode. There a commit can wait in the log file until the
 * next checkpoint, and a power loss can lose it. `PRAGMA wal_checkpoint(FULL)` syncs the log, copies
 * it into the database and syncs the database. The checkpoint waits inside SQLite, in its busy
 * handler, for a reader to end. The result row says `busy` = 1 only when that wait ended and a
 * reader still blocked the copy. The sync then answers false: it never tries again in a loop, and
 * the caller decides what a journal that is not durable means.
 *
 * In rollback-journal mode (for example an in-memory test database) the pragma answers busy = 0 and
 * each commit is already synced, so the sync succeeds.
 */
internal class CheckpointJournalSync(
    private val database: () -> SupportSQLiteDatabase,
    private val dispatcher: CoroutineDispatcher,
) : JournalSync {

    override suspend fun sync(): Boolean = withContext(dispatcher) { checkpoint() }

    /** True when the checkpoint ran to the end. A database error counts as "not durable". */
    private fun checkpoint(): Boolean = try {
        database().query(CHECKPOINT).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) == 0 }
    } catch (e: RuntimeException) {
        false
    }

    companion object {
        private const val CHECKPOINT: String = "PRAGMA wal_checkpoint(FULL)"
    }
}
