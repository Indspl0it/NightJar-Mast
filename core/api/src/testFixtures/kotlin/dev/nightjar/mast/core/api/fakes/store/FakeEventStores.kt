package dev.nightjar.mast.core.api.fakes.store

import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.core.api.store.EventQuery
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NormalizedEvent
import java.util.TreeMap

/**
 * An in-memory [EventStore]. It is thread-safe.
 *
 * - Events are kept by sequence number. A sequence number that is already stored is ignored.
 * - Every query is in ascending sequence number order, and every range is inclusive.
 * - The fake commits at once. That is the strongest behaviour the contract allows (the contract
 *   permits a delay of up to 1 second).
 * - [purgeBefore] keeps the events marked with [keepAsEvidence].
 * - Raw modem bytes come from [putRaw].
 *
 * Sequence numbers are unsigned 64-bit values stored in a [Long]. The fake orders them as signed
 * values; tests use sequence numbers below 2^63.
 */
public class FakeEventStore : EventStore {
    private val lock = Any()
    private val events = TreeMap<Long, NormalizedEvent>()
    private val raw = HashMap<RawEventRef, ByteArray>()
    private val evidence = HashSet<Long>()

    /** Every stored event in sequence order, without a store call. */
    public val all: List<NormalizedEvent>
        get() = synchronized(lock) { events.values.toList() }

    /** Stores the raw modem bytes of [ref], for [resolveRaw]. */
    public fun putRaw(ref: RawEventRef, bytes: ByteArray) {
        synchronized(lock) { raw[ref] = bytes.copyOf() }
    }

    /** Marks the events [seqs] as incident evidence, so [purgeBefore] keeps them. */
    public fun keepAsEvidence(seqs: Collection<Long>) {
        synchronized(lock) { evidence.addAll(seqs) }
    }

    override suspend fun appendBatch(events: List<NormalizedEvent>) {
        synchronized(lock) {
            for (event in events) this.events.putIfAbsent(event.seq, event)
        }
    }

    override suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int): List<NormalizedEvent> {
        requireLimit(limit)
        if (fromSeq > toSeq) return emptyList()
        return synchronized(lock) { events.subMap(fromSeq, true, toSeq, true).values.take(limit) }
    }

    override suspend fun query(query: EventQuery): List<NormalizedEvent> = synchronized(lock) {
        events.tailMap(query.afterSeq, false).values.asSequence()
            .filter { it.ts_wall_ms in query.fromWallMs..query.toWallMs }
            .filter { query.sims.isEmpty() || (it.sim >= SimSlot.DEVICE.index && SimSlot(it.sim) in query.sims) }
            .filter { query.types.isEmpty() || EventType.of(it) in query.types }
            .take(query.limit)
            .toList()
    }

    override suspend fun maxSeq(): Long? = synchronized(lock) { if (events.isEmpty()) null else events.lastKey() }

    override suspend fun resolveRaw(ref: RawEventRef): ByteArray? = synchronized(lock) { raw[ref]?.copyOf() }

    override suspend fun purgeBefore(cutoffWallMs: Long): Int = synchronized(lock) {
        val doomed = events.values.filter { it.ts_wall_ms < cutoffWallMs && it.seq !in evidence }.map { it.seq }
        doomed.forEach { events.remove(it) }
        doomed.size
    }

    private fun requireLimit(limit: Int) {
        require(limit in 1..EventQuery.MAX_LIMIT) { "The limit must be from 1 to ${EventQuery.MAX_LIMIT}: $limit" }
    }
}
