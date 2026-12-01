package dev.nightjar.mast.store.retention

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Time ranges that retention must not touch while work that reads them runs, for example an evidence
 * export that is being written. A hold lives in memory: when the process dies, the work that needed
 * it dies too.
 *
 * Order: [hold] waits for the delete batch that runs now, so every batch after [hold] returns sees
 * the hold. Rows that the export reads after [hold] returns are never deleted under it.
 */
class RetentionHolds {

    /** One active hold. [close] ends it. A second [close] does nothing. */
    inner class Hold internal constructor(private val id: Long) : AutoCloseable {
        override fun close() {
            synchronized(lock) { active.remove(id) }
        }
    }

    private val batchMutex = Mutex()
    private val lock = Any()
    private val active = LinkedHashMap<Long, LongRange>()
    private var nextId = 0L

    /** Holds the range from [fromMs] to [toMs], both included. */
    suspend fun hold(fromMs: Long, toMs: Long): Hold {
        require(fromMs <= toMs) { "A hold must not end before it starts" }
        return batchMutex.withLock {
            synchronized(lock) {
                val id = nextId++
                active[id] = fromMs..toMs
                Hold(id)
            }
        }
    }

    /** Runs one delete batch. A new hold waits until the batch ends. */
    internal suspend fun <T> duringBatch(block: () -> T): T = batchMutex.withLock { block() }

    /**
     * The held ranges, merged where they overlap or touch, ordered by start. More than
     * [MAX_RANGES] ranges become one range from the first start to the last end, which holds more and
     * never less.
     */
    fun activeRanges(): List<LongRange> {
        val ranges = synchronized(lock) { active.values.toList() }
        if (ranges.isEmpty()) return emptyList()
        val merged = ArrayList<LongRange>()
        for (range in ranges.sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && (last.last == Long.MAX_VALUE || range.first <= last.last + 1)) {
                merged[merged.size - 1] = last.first..maxOf(last.last, range.last)
            } else {
                merged += range
            }
        }
        return if (merged.size > MAX_RANGES) listOf(merged.first().first..merged.maxOf { it.last }) else merged
    }

    companion object {
        /** The most ranges that go into one delete query. */
        const val MAX_RANGES: Int = 16
    }
}
