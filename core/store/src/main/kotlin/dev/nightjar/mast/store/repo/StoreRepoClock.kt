package dev.nightjar.mast.store.repo

import android.os.SystemClock
import javax.inject.Inject

/**
 * The time source of the store repositories. Tests use a fixed clock.
 *
 * The incident tables keep only wall-clock times. The repositories turn them back into elapsed
 * real time against the current boot with [elapsedNsAt].
 */
interface StoreRepoClock {
    /** Monotonic nanoseconds since boot, including deep sleep. */
    fun elapsedNs(): Long

    /** Wall-clock UTC epoch milliseconds. */
    fun wallMs(): Long
}

/** The system clock: [SystemClock.elapsedRealtimeNanos] and [System.currentTimeMillis]. */
class SystemStoreRepoClock @Inject constructor() : StoreRepoClock {
    override fun elapsedNs(): Long = SystemClock.elapsedRealtimeNanos()

    override fun wallMs(): Long = System.currentTimeMillis()
}

/**
 * One reading of both clocks, so that every time of one record is computed against the same
 * instant.
 */
internal data class ClockReading(val elapsedNs: Long, val wallMs: Long) {
    /**
     * The elapsed real time of the wall-clock time [epochMs], against the current boot: the current
     * elapsed time minus the age of [epochMs]. The result can be negative for a time before this
     * boot. The arithmetic saturates, so a wrong wall clock never overflows.
     */
    fun elapsedNsAt(epochMs: Long): Long {
        val ageMs = saturatingSubtract(wallMs, epochMs)
        return saturatingSubtract(elapsedNs, saturatingMultiply(ageMs, NANOS_PER_MILLI))
    }

    companion object {
        private const val NANOS_PER_MILLI: Long = 1_000_000L

        /** Reads [clock] once. */
        fun of(clock: StoreRepoClock): ClockReading = ClockReading(clock.elapsedNs(), clock.wallMs())
    }
}

internal fun saturatingSubtract(a: Long, b: Long): Long {
    val result = a - b
    // Overflow happens only when the signs of a and b differ and the sign of the result differs from a.
    return if ((a xor b) and (a xor result) < 0) {
        if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        result
    }
}

internal fun saturatingAdd(a: Long, b: Long): Long {
    val result = a + b
    return if ((a xor result) and (b xor result) < 0) {
        if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    } else {
        result
    }
}

internal fun saturatingMultiply(a: Long, b: Long): Long {
    val high = Math.multiplyHigh(a, b)
    val low = a * b
    // The product fits when the high word is the sign extension of the low word.
    return if ((high == 0L && low >= 0) || (high == -1L && low < 0)) {
        low
    } else if ((a < 0) xor (b < 0)) {
        Long.MIN_VALUE
    } else {
        Long.MAX_VALUE
    }
}
