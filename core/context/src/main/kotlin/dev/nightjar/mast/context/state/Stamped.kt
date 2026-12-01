package dev.nightjar.mast.context.state

/**
 * One context value with the time it was last set.
 *
 * @property value the value.
 * @property atNs the elapsed-realtime time of the event that set the value, in nanoseconds.
 * @property stale true when the value came from a saved snapshot and was already older than
 *   [ContextTiming.STALE_AFTER_NS] at restore time. A live event clears it.
 */
data class Stamped<out T : Any>(val value: T, val atNs: Long, val stale: Boolean = false) {
    /** True when the value is stale, or older than [maxAgeNs] at [nowNs]. */
    fun isStaleAt(nowNs: Long, maxAgeNs: Long = ContextTiming.STALE_AFTER_NS): Boolean =
        stale || ageNs(nowNs) > maxAgeNs

    /** The age of the value at [nowNs]. A value from the future has age 0. */
    fun ageNs(nowNs: Long): Long = (nowNs - atNs).coerceAtLeast(0L)
}

/** The value, or null when it is absent or stale at [nowNs]. Stale values read as unknown. */
fun <T : Any> Stamped<T>?.freshOrNull(nowNs: Long): T? =
    if (this == null || isStaleAt(nowNs)) null else value

/** Time limits of the context record. */
object ContextTiming {
    /** A value older than 10 minutes is stale. */
    const val STALE_AFTER_NS: Long = 10L * 60 * 1_000_000_000

    /** A saved snapshot is used at start only when it is at most 30 seconds old. */
    const val SNAPSHOT_MAX_AGE_MS: Long = 30_000L

    /**
     * A disconnection of at least 30 minutes (for example a flight) is a long disconnection. This
     * is the value of the long disconnection in the gate settings file.
     */
    const val LONG_DISCONNECT_NS: Long = 30L * 60 * 1_000_000_000

    /** Disconnections are counted over the last hour. */
    const val DISCONNECT_WINDOW_NS: Long = 60L * 60 * 1_000_000_000

    /** At most this many disconnections are kept. Older ones are dropped and counted. */
    const val MAX_DISCONNECTS: Int = 64

    /** Signal samples are kept for 10 minutes. */
    const val SIGNAL_WINDOW_NS: Long = 10L * 60 * 1_000_000_000

    /** At most this many signal samples are kept. */
    const val MAX_SIGNAL_SAMPLES: Int = 120

    /** Network type changes that NightJar or the user made are kept for 10 minutes. */
    const val OWN_CHANGE_WINDOW_NS: Long = 10L * 60 * 1_000_000_000

    /** At most this many own network type changes are kept. */
    const val MAX_OWN_CHANGES: Int = 32

    /** At most this many algorithm entries (layer and network type pairs) are kept. */
    const val MAX_ALGORITHM_ENTRIES: Int = 16

    const val NS_PER_MS: Long = 1_000_000L
}
