package dev.nightjar.mast.policy.merge

import java.util.concurrent.atomic.AtomicLong

/**
 * Sequence numbers of the events that the policy parts publish as the app source.
 *
 * The events table keeps one row for each boot, source and sequence number, and drops a second
 * row with the same key. Every publisher of the app source therefore counts in its own range:
 * the wall time in milliseconds times 1000, plus a fixed offset of the publisher. The numbers
 * never go back and never repeat.
 */
class WallSeq(private val offset: Long) {
    private val last = AtomicLong(0L)

    /** The next sequence number for an event made at [wallMs]. */
    fun next(wallMs: Long): Long {
        val base = wallMs.coerceAtLeast(0L) * PER_MS + offset
        return last.updateAndGet { maxOf(it + 1, base) }
    }

    companion object {
        /** The offset of the policy state change events. */
        const val POLICY_STATE_OFFSET: Long = 400L

        /** The offset of the drift events of the reconciler. */
        const val DRIFT_OFFSET: Long = 600L
        private const val PER_MS: Long = 1_000L
    }
}
