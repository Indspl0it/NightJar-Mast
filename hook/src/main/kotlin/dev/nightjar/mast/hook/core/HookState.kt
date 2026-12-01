package dev.nightjar.mast.hook.core

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Runtime state of one plug-in in this process: failure count and self-disable flag.
 *
 * The first failure switches the plug-in off. There is no re-enable, no retry and no timer: a
 * disabled hook stays off until the process ends.
 *
 * The hot path reads only [disabled] (a volatile field). Failures take the object lock, which is
 * rare by design.
 */
class HookState internal constructor(val hookId: String) {
    /** Set once and never cleared: a disabled hook stays off for the process lifetime. */
    @Volatile
    var disabled: Boolean = false
        private set

    @Volatile
    var disabledReason: String? = null
        private set

    private var total = 0L

    private val installedHooks = AtomicInteger(0)
    private val unresolvedTargets = AtomicInteger(0)
    private val droppedBackground = AtomicLong(0)

    val totalFailures: Long get() = synchronized(this) { total }
    val hookCount: Int get() = installedHooks.get()
    val unresolvedCount: Int get() = unresolvedTargets.get()
    val droppedBackgroundCount: Long get() = droppedBackground.get()

    internal fun onInstalled() {
        installedHooks.incrementAndGet()
    }

    internal fun onUnresolved() {
        unresolvedTargets.incrementAndGet()
    }

    /** Counts one dropped background task and returns the new total. */
    internal fun onBackgroundDropped(): Long = droppedBackground.incrementAndGet()

    /**
     * Records one failure and switches the hook off. Returns the number of failures so far and
     * whether this failure switched the hook off.
     */
    internal fun recordFailure(error: String): FailureOutcome = synchronized(this) {
        total++
        val disableNow = !disabled
        if (disableNow) {
            disabledReason = "failed: $error"
            disabled = true
        }
        FailureOutcome(total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), disableNow)
    }

    internal data class FailureOutcome(val failures: Int, val disabledNow: Boolean)
}
