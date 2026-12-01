package dev.nightjar.mast.core.api.fakes.store

import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException

/**
 * An in-memory [JournalStore] that models durability. It is thread-safe.
 *
 * The fake keeps two copies: a "disk" copy, written before each call returns, and the live view
 * that the calls read. [simulateRestart] throws the live view away and rebuilds it from the disk
 * copy, as a new process would. So a test can prove that a record written by [begin] or
 * [transition] survives a process restart.
 *
 * [crashOnNextWrite] makes the next [begin] or [transition] throw [IOException] before anything
 * reaches the disk copy, as a process killed in the middle of the write. The live view is not
 * changed either.
 *
 * Rules:
 * - [begin] needs state [JournalState.BEGUN], a transaction ID other than 0 and a new ID. Else it
 *   returns false and stores nothing.
 * - [transition] allows BEGUN to COMMITTED, ABORTED or FAILED, and COMMITTED or FAILED to REVERTED. A commit
 *   sets the commit time, a revert sets the revert time, both keep [readback] when given. A failed or aborted record keeps it too, like the Room store. ABORTED
 *   needs an abort reason. Read-back text must be lower-case hexadecimal bytes. Any other change
 *   returns false and changes nothing.
 * - [unresolved]: every BEGUN record, and every COMMITTED risky record whose watchdog time has not
 *   passed ([clockMs] at or before `watchdogUntilMs`). Oldest first: by begin time, then by
 *   transaction ID (unsigned).
 * - [newestFirst] and [observe]: by begin time, newest first, then by transaction ID (unsigned),
 *   highest first. [newestFirst] with an unknown [before] ID returns an empty list.
 *
 * @param clockMs The wall clock for the watchdog check, in milliseconds.
 */
public class FakeJournalStore(private val clockMs: () -> Long = { 0L }) : JournalStore {
    private val lock = Any()
    private val disk = LinkedHashMap<Long, JournalRecord>()
    private val live = LinkedHashMap<Long, JournalRecord>()
    private val flow = MutableStateFlow<List<JournalRecord>>(emptyList())
    private var crashNext = false

    /** The count of simulated restarts. */
    public var restarts: Int = 0
        private set

    /** The records on the "disk", newest first, without a store call. */
    public val persisted: List<JournalRecord>
        get() = synchronized(lock) { disk.values.sortedWith(NEWEST_FIRST) }

    /** Makes the next write throw [IOException] before anything is stored. */
    public fun crashOnNextWrite() {
        synchronized(lock) { crashNext = true }
    }

    /** Rebuilds the live view from the disk copy, as after a process restart. */
    public fun simulateRestart() {
        synchronized(lock) {
            live.clear()
            live.putAll(disk)
            crashNext = false
            restarts += 1
            publishLocked()
        }
    }

    override suspend fun begin(record: JournalRecord): Boolean = synchronized(lock) {
        if (record.state != JournalState.BEGUN) return false
        if (record.txnId.value == 0L || record.txnId.value in live) return false
        writeLocked(record)
        true
    }

    override suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String?,
        abortReason: String?,
    ): Boolean = synchronized(lock) {
        val current = live[txn.value] ?: return false
        val allowed = when (current.state) {
            JournalState.BEGUN -> state == JournalState.COMMITTED || state == JournalState.ABORTED || state == JournalState.FAILED
            JournalState.COMMITTED, JournalState.FAILED -> state == JournalState.REVERTED
            JournalState.ABORTED, JournalState.REVERTED -> false
        }
        if (!allowed) return false
        val next = try {
            when (state) {
                JournalState.COMMITTED -> current.copy(state = state, committedMs = atMs, readback = readback ?: current.readback)
                JournalState.REVERTED -> current.copy(state = state, revertedMs = atMs, readback = readback ?: current.readback)
                JournalState.ABORTED, JournalState.FAILED ->
                    current.copy(state = state, abortReason = abortReason, readback = readback ?: current.readback)
                JournalState.BEGUN -> return false
            }
        } catch (e: IllegalArgumentException) {
            // The record checks refused the values, for example a missing abort reason or bad hex.
            return false
        }
        writeLocked(next)
        true
    }

    override suspend fun get(txn: TxnId): JournalRecord? = synchronized(lock) { live[txn.value] }

    override suspend fun unresolved(): List<JournalRecord> {
        val now = clockMs()
        return synchronized(lock) {
            live.values.filter { record ->
                when (record.state) {
                    JournalState.BEGUN -> true
                    JournalState.COMMITTED -> record.risky && record.watchdogUntilMs?.let { now <= it } == true
                    else -> false
                }
            }.sortedWith(OLDEST_FIRST)
        }
    }

    override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return synchronized(lock) {
            val sorted = live.values.sortedWith(NEWEST_FIRST)
            val start = if (before == null) {
                0
            } else {
                val index = sorted.indexOfFirst { it.txnId == before }
                if (index < 0) return emptyList()
                index + 1
            }
            sorted.drop(start).take(limit)
        }
    }

    override fun observe(limit: Int): Flow<List<JournalRecord>> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return flow.map { it.take(limit) }
    }

    private fun writeLocked(record: JournalRecord) {
        if (crashNext) {
            crashNext = false
            throw IOException("simulated crash during the journal write")
        }
        disk[record.txnId.value] = record
        live[record.txnId.value] = record
        publishLocked()
    }

    private fun publishLocked() {
        flow.value = live.values.sortedWith(NEWEST_FIRST)
    }

    private companion object {
        val OLDEST_FIRST: Comparator<JournalRecord> = Comparator { a, b ->
            val byTime = a.begunMs.compareTo(b.begunMs)
            if (byTime != 0) byTime else java.lang.Long.compareUnsigned(a.txnId.value, b.txnId.value)
        }
        val NEWEST_FIRST: Comparator<JournalRecord> = OLDEST_FIRST.reversed()
    }
}
