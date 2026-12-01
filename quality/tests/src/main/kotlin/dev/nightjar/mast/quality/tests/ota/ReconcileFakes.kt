package dev.nightjar.mast.quality.tests.ota

import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.policy.merge.PolicyClock
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import nightjar.contract.v1.NormalizedEvent

/**
 * The clocks of the OTA reconcile test. The elapsed clock is the real monotonic clock. The wall
 * clock always moves forward, so each revert record gets a new transaction ID.
 */
internal class TestClocks : Clock, PolicyClock {
    private val lastWallMs = AtomicLong(0L)

    override fun elapsedNs(): Long = System.nanoTime()

    override fun wallMs(): Long = lastWallMs.updateAndGet { last -> maxOf(System.currentTimeMillis(), last + 1L) }
}

/**
 * An in-memory enforcement journal with the transition rules of the real store: a record begins
 * once in BEGUN, a BEGUN record ends in COMMITTED, ABORTED or FAILED, and a COMMITTED record can
 * become REVERTED.
 */
internal class MemoryJournal : JournalStore {
    private val lock = Any()
    private val records = LinkedHashMap<TxnId, JournalRecord>()
    private val version = MutableStateFlow(0L)

    /** Every record, in the order they began. */
    fun all(): List<JournalRecord> = synchronized(lock) { records.values.toList() }

    override suspend fun begin(record: JournalRecord): Boolean {
        val added = synchronized(lock) {
            if (record.state != JournalState.BEGUN || record.txnId in records) {
                false
            } else {
                records[record.txnId] = record
                true
            }
        }
        if (added) version.update { it + 1 }
        return added
    }

    override suspend fun transition(
        txn: TxnId,
        state: JournalState,
        atMs: Long,
        readback: String?,
        abortReason: String?,
    ): Boolean {
        val changed = synchronized(lock) {
            val record = records[txn]
            val next = record?.let { moved(it, state, atMs, readback, abortReason) }
            if (next != null) records[txn] = next
            next != null
        }
        if (changed) version.update { it + 1 }
        return changed
    }

    override suspend fun get(txn: TxnId): JournalRecord? = synchronized(lock) { records[txn] }

    override suspend fun unresolved(): List<JournalRecord> = synchronized(lock) {
        records.values
            .filter { it.state == JournalState.BEGUN || (it.state == JournalState.COMMITTED && it.risky) }
            .sortedBy { it.txnId.value }
    }

    override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> = synchronized(lock) {
        records.values
            .filter { before == null || it.txnId.value < before.value }
            .sortedByDescending { it.txnId.value }
            .take(limit.coerceAtLeast(0))
    }

    override fun observe(limit: Int): Flow<List<JournalRecord>> = version.map { newestFirst(limit) }

    private companion object {
        /** The record after the move to [state], or null when the move is not allowed. */
        fun moved(
            record: JournalRecord,
            state: JournalState,
            atMs: Long,
            readback: String?,
            abortReason: String?,
        ): JournalRecord? = when {
            record.state == JournalState.BEGUN && state == JournalState.COMMITTED ->
                record.copy(state = state, readback = readback, committedMs = atMs)
            record.state == JournalState.BEGUN &&
                (state == JournalState.ABORTED || state == JournalState.FAILED) ->
                record.copy(state = state, readback = readback, abortReason = abortReason ?: state.name.lowercase())
            record.state == JournalState.COMMITTED && state == JournalState.REVERTED ->
                record.copy(state = state, readback = readback, revertedMs = atMs)
            else -> null
        }
    }
}

/** An in-memory policy store. */
internal class MemoryPolicyStore : PolicyStateStore {
    private val states = MutableStateFlow<Map<SimSlot, PolicyState>>(emptyMap())

    @Volatile
    private var entries: List<DesiredStateEntry> = emptyList()

    override suspend fun get(sim: SimSlot): PolicyState? = states.value[sim]

    override suspend fun put(state: PolicyState) {
        states.value = states.value + (state.sim to state)
    }

    override fun observe(): Flow<List<PolicyState>> = states.map { it.values.sortedBy { state -> state.sim.index } }

    override suspend fun desired(): List<DesiredStateEntry> = entries

    override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
        this.entries = entries.toList()
    }
}

/** An event bus that keeps what is published and delivers nothing. */
internal class QuietBus : EventBus {
    val published: MutableList<NormalizedEvent> = Collections.synchronizedList(mutableListOf())
    private val statsFlow = MutableStateFlow(BusStats(published = 0L, dropped = 0L, reorderWindowMs = 0L, lagMs = 0L))

    override suspend fun publish(events: List<NormalizedEvent>) {
        published += events
    }

    override fun tryPublish(event: NormalizedEvent): Boolean {
        published += event
        return true
    }

    override fun events(filter: EventFilter): Flow<NormalizedEvent> = emptyFlow()

    override val stats: StateFlow<BusStats> = statsFlow.asStateFlow()
}
