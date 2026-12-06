package dev.nightjar.mast.enforcement.runtime

import java.util.concurrent.atomic.AtomicLong

/**
 * Sequence numbers of the events that the enforcement runtime publishes as the app source.
 *
 * The events table keeps one row for each boot, source and sequence number, and drops a second
 * row with the same key. Every publisher of the app source therefore counts in its own range:
 * the wall time in milliseconds times 1000, plus a fixed offset of the publisher. The numbers
 * never go back and never repeat.
 */
internal class WallSeq(private val offset: Long = OFFSET) {
    private val last = AtomicLong(0L)

    /** The next sequence number for an event made at [wallMs]. */
    fun next(wallMs: Long): Long {
        val base = wallMs.coerceAtLeast(0L) * PER_MS + offset
        return last.updateAndGet { maxOf(it + 1, base) }
    }

    internal companion object {
        /** The offset of the enforcement runtime. Other app publishers use other offsets (100 to 950). */
        const val OFFSET: Long = 200L
        const val PER_MS: Long = 1_000L
    }
}
