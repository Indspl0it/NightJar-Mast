package dev.nightjar.mast.store.retention

import android.os.SystemClock

/** The clocks that the retention job reads. Tests give their own. */
interface RetentionClock {
    /** Wall-clock time, UTC epoch milliseconds. The user or the network can change it. */
    fun wallMs(): Long

    /** Time since boot in milliseconds. It never jumps, and it starts again at each boot. */
    fun elapsedMs(): Long
}

/** The system clocks. */
object SystemRetentionClock : RetentionClock {
    override fun wallMs(): Long = System.currentTimeMillis()

    override fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}

/** The two clock values of the end of the last run. */
internal data class ClockMark(val wallMs: Long, val elapsedMs: Long)

/** The time a run uses, and why it differs from the wall clock. */
internal data class ClockDecision(val nowMs: Long?, val adjustment: ClockAdjustment)

/** How the run time differs from the wall clock. */
enum class ClockAdjustment {
    /** The run uses the wall clock. */
    NONE,

    /**
     * The wall clock moved forward faster than the time since boot after the last run. The run uses
     * the last run time plus the time since boot, so a jump forward does not delete data early.
     */
    FORWARD_JUMP_IN_BOOT,

    /**
     * After a boot, the wall clock is far after the newest stored data. The run uses the newest data
     * time plus [ClockGuard.MAX_AHEAD_AFTER_BOOT_MS].
     */
    FAR_AHEAD_AFTER_BOOT,

    /** The wall clock is before 1970. The run deletes nothing. */
    INVALID,
}

/**
 * Picks the time a retention run uses. A wrong clock must never delete data early. A clock that
 * moved back only makes the run delete less, so it is used as is.
 */
internal object ClockGuard {

    /** A difference smaller than this between the two clocks is normal drift or a time sync. */
    const val DRIFT_TOLERANCE_MS: Long = 10L * 60 * 1000

    /** After a boot, the wall clock may be at most this far after the newest stored data: 30 days. */
    const val MAX_AHEAD_AFTER_BOOT_MS: Long = 30L * 24 * 60 * 60 * 1000

    /**
     * True when the run is in the same boot as [last] (the time since boot did not go back). Only a
     * new boot or a first run needs the newest data time.
     */
    fun sameBoot(last: ClockMark?, elapsedMs: Long): Boolean = last != null && elapsedMs >= last.elapsedMs

    /**
     * @param wallMs the wall clock now.
     * @param elapsedMs the time since boot now.
     * @param last the clock values of the end of the last run, or null for a first run.
     * @param newestDataMs the newest time in the retention tables, or null when they are empty or the
     *   value is not needed (same boot).
     */
    fun decide(wallMs: Long, elapsedMs: Long, last: ClockMark?, newestDataMs: Long?): ClockDecision {
        if (wallMs < 0) return ClockDecision(null, ClockAdjustment.INVALID)
        if (last != null && sameBoot(last, elapsedMs)) {
            val expected = saturatingAdd(last.wallMs, elapsedMs - last.elapsedMs)
            return if (wallMs > saturatingAdd(expected, DRIFT_TOLERANCE_MS)) {
                ClockDecision(expected, ClockAdjustment.FORWARD_JUMP_IN_BOOT)
            } else {
                ClockDecision(wallMs, ClockAdjustment.NONE)
            }
        }
        if (newestDataMs != null) {
            val limit = saturatingAdd(newestDataMs, MAX_AHEAD_AFTER_BOOT_MS)
            if (wallMs > limit) return ClockDecision(limit, ClockAdjustment.FAR_AHEAD_AFTER_BOOT)
        }
        return ClockDecision(wallMs, ClockAdjustment.NONE)
    }

    private fun saturatingAdd(a: Long, b: Long): Long {
        val sum = a + b
        // Overflow happens only when both have the same sign and the sum has the other sign.
        return if ((a xor sum) and (b xor sum) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else sum
    }
}
