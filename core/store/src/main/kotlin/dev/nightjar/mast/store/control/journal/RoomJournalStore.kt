package dev.nightjar.mast.store.control.journal

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.control.RoomJournalDao
import dev.nightjar.mast.store.control.toRow
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.writer.StoreWriterDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The enforcement journal over the `journal` table of the encrypted store.
 *
 * Durability: [begin] and [transition] return only after the row is committed and the
 * [JournalSync] has made the commit durable on disk. When the sync fails after a begin, the new
 * row is marked aborted (best effort) and [begin] returns false, so no change starts on a record
 * that a power loss could lose. When the sync fails after a transition, [transition] throws
 * [IOException]: the runtime then treats the step as not persisted, and the start-up resolution
 * settles the record.
 *
 * A row that cannot be read back as a [JournalRecord] (a corrupt value) makes [get] and
 * [unresolved] throw [IllegalStateException], so an open record is never hidden. The history
 * lists ([newestFirst], [observe]) leave such a row out.
 *
 * One mutex orders every write of this process, so a transition always reads the current state.
 */
@Singleton
class RoomJournalStore internal constructor(
    private val dao: RoomJournalDao,
    private val sync: JournalSync,
    private val nowMs: () -> Long,
) : JournalStore {
    @Inject
    constructor(
        db: NightJarDatabase,
        @StoreWriterDispatcher dispatcher: CoroutineDispatcher,
    ) : this(
        dao = db.journalDao(),
        sync = CheckpointJournalSync({ db.openHelper.writableDatabase }, dispatcher),
        // The watchdog end time is wall-clock UTC, so the comparison uses the wall clock too.
        nowMs = System::currentTimeMillis,
    )

    private val writeLock = Mutex()

    override suspend fun begin(record: JournalRecord): Boolean = writeLock.withLock {
        if (record.state != JournalState.BEGUN || record.txnId.value == 0L) return false
        val txnText = record.txnId.toText()
        if (dao.get(txnText) != null) return false
        val revertOf = record.revertOf
        if (revertOf != null && dao.get(revertOf.toText()) == null) return false
        try {
            dao.begin(JournalMapping.toRow(record))
        } catch (e: IllegalArgumentException) {
            // A row with the same txn id, written between the check and the insert.
            return false
        }
        if (sync.sync()) return true
        // The begin record is not durable. Close it, so that no change starts on it.
        val aborted = record.copy(state = JournalState.ABORTED, abortReason = NOT_DURABLE)
        try {
            dao.update(JournalMapping.toRow(aborted))
            sync.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Best effort: an open record on the previous value is aborted at the next start.
        }
        false
    }

    override suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String?,
        abortReason: String?,
    ): Boolean = writeLock.withLock {
        val current = dao.get(txn.toText())?.let { JournalMapping.toRecord(it) } ?: return false
        if (!allowed(current.state, state)) return false
        val next = try {
            when (state) {
                JournalState.COMMITTED ->
                    current.copy(state = state, committedMs = atMs, readback = readback ?: current.readback)
                JournalState.REVERTED ->
                    current.copy(state = state, revertedMs = atMs, readback = readback ?: current.readback)
                JournalState.ABORTED, JournalState.FAILED ->
                    current.copy(state = state, abortReason = abortReason, readback = readback ?: current.readback)
                JournalState.BEGUN -> return false
            }
        } catch (e: IllegalArgumentException) {
            // The record checks refused the values: a missing abort reason, or a value that is not hex.
            return false
        }
        if (!dao.update(JournalMapping.toRow(next))) return false
        if (!sync.sync()) throw IOException("The journal transition of txn ${txn.toText()} is not durable.")
        true
    }

    override suspend fun get(txn: TxnId): JournalRecord? =
        dao.get(txn.toText())?.let { JournalMapping.toRecord(it) }

    override suspend fun unresolved(): List<JournalRecord> {
        val now = nowMs()
        val begun = dao.entitiesInState(JournalState.BEGUN.key)
        val watched = dao.entitiesInState(JournalState.COMMITTED.key).filter { entity ->
            entity.risky && entity.watchdogUntilMs?.let { now <= it } == true
        }
        return (begun + watched).map { JournalMapping.toRecord(it.toRow()) }.sortedWith(OLDEST_FIRST)
    }

    override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        val page = if (before == null) {
            dao.observeRecentEntities(limit.coerceAtMost(MAX_PAGE)).first()
        } else {
            // The DAO has no cursor query. Read a bounded newest window and page inside it.
            val window = dao.observeRecentEntities(SCAN_WINDOW).first()
            val index = window.indexOfFirst { it.txnId == before.toText() }
            if (index < 0) return emptyList()
            window.drop(index + 1).take(limit.coerceAtMost(MAX_PAGE))
        }
        return page.mapNotNull { readable(it) }
    }

    override fun observe(limit: Int): Flow<List<JournalRecord>> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return dao.observeRecentEntities(limit.coerceAtMost(MAX_PAGE))
            .map { list -> list.mapNotNull { readable(it) } }
    }

    private fun readable(entity: JournalEntity): JournalRecord? = try {
        JournalMapping.toRecord(entity.toRow())
    } catch (e: IllegalStateException) {
        null
    }

    companion object {
        /** The abort reason of a begin record that could not be made durable. */
        const val NOT_DURABLE: String = "journal_not_durable"

        /** The most records that one list returns. */
        const val MAX_PAGE: Int = 1_000

        /** The newest records that [newestFirst] searches for its cursor. Older pages are empty. */
        const val SCAN_WINDOW: Int = 10_000

        private val OLDEST_FIRST: Comparator<JournalRecord> = Comparator { a, b ->
            val byTime = a.begunMs.compareTo(b.begunMs)
            if (byTime != 0) byTime else java.lang.Long.compareUnsigned(a.txnId.value, b.txnId.value)
        }

        /** The allowed state changes: begun to committed, aborted or failed; committed or failed to reverted. */
        internal fun allowed(from: JournalState, to: JournalState): Boolean = when (from) {
            JournalState.BEGUN ->
                to == JournalState.COMMITTED || to == JournalState.ABORTED || to == JournalState.FAILED
            JournalState.COMMITTED, JournalState.FAILED -> to == JournalState.REVERTED
            JournalState.ABORTED, JournalState.REVERTED -> false
        }
    }
}
