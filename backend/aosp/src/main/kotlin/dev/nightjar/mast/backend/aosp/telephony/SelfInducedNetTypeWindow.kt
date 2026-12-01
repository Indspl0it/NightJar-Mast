package dev.nightjar.mast.backend.aosp.telephony

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers when NightJar itself changed the allowed network types of a SIM, so that the network
 * type collector can mark the network type change that follows as caused by NightJar.
 *
 * The action that changes the allowed network types calls [record] for the SIM slot. The
 * collector asks [isWithin] when it sees a network type change. Thread-safe.
 *
 * Only the time is kept, in memory. After a process restart no change is remembered, so a
 * change in the first seconds after the restart has the unknown cause, never a false "NightJar".
 */
public class SelfInducedNetTypeWindow(
    private val elapsedNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val changedAt = ConcurrentHashMap<Int, Long>()

    /** Records that NightJar changed the allowed network types of SIM [slot] now. */
    public fun record(slot: Int) {
        if (slot !in 0 until MAX_SLOTS) return
        changedAt[slot] = elapsedNanos().coerceAtLeast(0)
    }

    /**
     * True when NightJar changed the allowed network types of SIM [slot] at most [windowNanos]
     * before [nowNanos]. A record later than [nowNanos] counts as within the window, because the
     * two clocks are read on different threads.
     */
    public fun isWithin(slot: Int, nowNanos: Long, windowNanos: Long): Boolean {
        val at = changedAt[slot] ?: return false
        if (at >= nowNanos) return true
        return nowNanos - at <= windowNanos
    }

    private companion object {
        /** More slots than any phone has. Keeps the map bounded. */
        const val MAX_SLOTS: Int = 8
    }
}
