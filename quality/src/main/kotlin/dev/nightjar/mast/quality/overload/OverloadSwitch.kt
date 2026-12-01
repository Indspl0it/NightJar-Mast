package dev.nightjar.mast.quality.overload

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The switch of the busy analyzer. Off by default, so the analyzer does nothing.
 *
 * A device test turns it on through the debug control for a limited time. Each switch-on has an
 * end time, at most [MAX_DURATION_MS] away, so a test that stops early never leaves the analyzer
 * busy for long. The switch is in the `:quality` module, which only debug builds include.
 *
 * Thread safe: the analyzer reads it on the SIM lane threads while the control changes it.
 *
 * @param elapsedMs The elapsed-realtime clock, in milliseconds.
 */
@Singleton
public class OverloadSwitch internal constructor(private val elapsedMs: () -> Long) {

    @Inject
    public constructor() : this(SystemClock::elapsedRealtime)

    /** One switch-on: [cpuMsPerEvent] of thread CPU for each load event, until [untilElapsedMs]. */
    public data class Active(val cpuMsPerEvent: Int, val untilElapsedMs: Long)

    /** What the switch and the analyzer did, for the debug control. */
    public data class Snapshot(
        val on: Boolean,
        val cpuMsPerEvent: Int,
        val remainingMs: Long,
        val busySteps: Long,
        val busyCpuMs: Long,
        val ignoredSteps: Long,
    )

    private val active = AtomicReference<Active?>(null)
    private val busySteps = AtomicLong(0L)
    private val busyCpuNs = AtomicLong(0L)
    private val ignoredSteps = AtomicLong(0L)

    /**
     * Turns the switch on for [durationMs]. A switch-on that is in effect is replaced. The counters
     * start again from zero.
     *
     * @throws IllegalArgumentException when [cpuMsPerEvent] is not in 1..[MAX_CPU_MS_PER_EVENT] or
     *   [durationMs] is not in 1..[MAX_DURATION_MS].
     */
    public fun turnOn(cpuMsPerEvent: Int, durationMs: Long): Active {
        require(cpuMsPerEvent in 1..MAX_CPU_MS_PER_EVENT) {
            "The CPU time for each event must be 1 to $MAX_CPU_MS_PER_EVENT ms: $cpuMsPerEvent"
        }
        require(durationMs in 1..MAX_DURATION_MS) { "The duration must be 1 to $MAX_DURATION_MS ms: $durationMs" }
        busySteps.set(0L)
        busyCpuNs.set(0L)
        ignoredSteps.set(0L)
        val next = Active(cpuMsPerEvent, saturatingAdd(elapsedMs(), durationMs))
        active.set(next)
        return next
    }

    /** Turns the switch off. The counters keep their values for a last read. */
    public fun turnOff() {
        active.set(null)
    }

    /** The CPU time to use for one load event now, or 0 when the switch is off or its time ended. */
    public fun cpuMsNow(): Int {
        val current = active.get() ?: return 0
        if (elapsedMs() >= current.untilElapsedMs) {
            // The time ended: turn off, unless a new switch-on came in between.
            active.compareAndSet(current, null)
            return 0
        }
        return current.cpuMsPerEvent
    }

    /** Counts one busy step that used [cpuNs] of thread CPU time. */
    public fun recordBusy(cpuNs: Long) {
        busySteps.incrementAndGet()
        busyCpuNs.addAndGet(cpuNs.coerceAtLeast(0L))
    }

    /** Counts one load event that came while the switch was off. */
    public fun recordIgnored() {
        ignoredSteps.incrementAndGet()
    }

    /** The state of the switch and its counters. */
    public fun snapshot(): Snapshot {
        val cpuMs = cpuMsNow()
        val current = active.get()
        val remaining = if (cpuMs == 0 || current == null) {
            0L
        } else {
            (current.untilElapsedMs - elapsedMs()).coerceAtLeast(0L)
        }
        return Snapshot(
            on = cpuMs > 0,
            cpuMsPerEvent = cpuMs,
            remainingMs = remaining,
            busySteps = busySteps.get(),
            busyCpuMs = busyCpuNs.get() / NS_PER_MS,
            ignoredSteps = ignoredSteps.get(),
        )
    }

    public companion object {
        /** The most CPU time that one load event may use. */
        public const val MAX_CPU_MS_PER_EVENT: Int = 200

        /** The longest time that one switch-on lasts. */
        public const val MAX_DURATION_MS: Long = 10L * 60L * 1_000L

        private const val NS_PER_MS = 1_000_000L

        private fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if (((a xor sum) and (b xor sum)) < 0) Long.MAX_VALUE else sum
        }
    }
}
