package dev.nightjar.mast.backend.aosp.observe

import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/**
 * The event sequence counters of one backend, one counter per source.
 *
 * The contract makes the sequence monotonic per backend and source. Several collectors share one
 * source (the telephony, SIM and carrier config collectors all use FW), so they must share one
 * counter. The values are unsigned 64-bit numbers stored in a [Long]. A counter at the largest
 * value stays there and never wraps to zero.
 *
 * Thread-safe.
 *
 * @param sources The sources that get a counter. Each counter starts so that the first value is 1.
 */
public class SourceSequences(sources: Set<Source>) {
    private val counters: Map<Source, AtomicLong> = sources.associateWith { AtomicLong(0L) }

    init {
        require(sources.isNotEmpty()) { "At least one source needs a counter" }
    }

    /** Returns the next sequence number of [source]. */
    public fun next(source: Source): Long {
        val counter = requireNotNull(counters[source]) { "No sequence counter for source $source" }
        return counter.updateAndGet { current -> if (current == UNSIGNED_MAX) current else current + 1 }
    }

    /** The next-number function of [source], for a collector or a stamper. */
    public fun counter(source: Source): () -> Long {
        requireNotNull(counters[source]) { "No sequence counter for source $source" }
        return { next(source) }
    }

    /**
     * Makes the next number of every source at least [first] (unsigned). A counter that is already
     * past it does not change, so the sequence never goes back. Zero changes nothing, because
     * every number is at least zero.
     */
    public fun advanceTo(first: Long) {
        if (first == 0L) return
        val floor = first - 1
        for (counter in counters.values) {
            counter.updateAndGet { current -> if (java.lang.Long.compareUnsigned(current, floor) < 0) floor else current }
        }
    }

    private companion object {
        /** The largest unsigned 64-bit value. */
        const val UNSIGNED_MAX: Long = -1L
    }
}
