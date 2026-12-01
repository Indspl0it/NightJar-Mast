package dev.nightjar.mast.hook.plugins.aosp.ril

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/** The binder caller of the current thread. */
internal data class Caller(val uid: Int, val pid: Int)

/**
 * The callers that the device profile expects to send vendor radio requests, as Android app IDs
 * (the user part of a UID removed). The policy snapshot reader replaces the set. Until then the
 * set holds the system server and the phone process.
 *
 * The phone process itself is always expected, whatever the set holds: a request that the phone
 * sends on its own threads carries the phone's UID, and that is not a foreign caller.
 */
object RilKnownCallers {
    /** App ID of the system server. */
    const val SYSTEM_APP_ID: Int = 1000

    /** App ID of the phone process. */
    const val PHONE_APP_ID: Int = 1001

    /** Largest number of app IDs that [replace] keeps. */
    const val MAX_ENTRIES: Int = 256

    /** UIDs of one Android user span this many values. */
    internal const val PER_USER_RANGE: Int = 100_000

    private val DEFAULT: Set<Int> = setOf(SYSTEM_APP_ID, PHONE_APP_ID)

    @Volatile
    private var appIds: Set<Int> = DEFAULT

    /**
     * Replaces the expected app IDs. Values outside 0 until [PER_USER_RANGE] are ignored, and
     * only the first [MAX_ENTRIES] valid values are kept.
     */
    fun replace(newAppIds: Collection<Int>) {
        appIds = newAppIds.asSequence()
            .filter { it in 0 until PER_USER_RANGE }
            .distinct()
            .take(MAX_ENTRIES)
            .toSet()
    }

    /** Goes back to the default set. */
    fun reset() {
        appIds = DEFAULT
    }

    /** True when [uid] belongs to an expected app ID in any user. A negative UID is never expected. */
    fun isKnown(uid: Int): Boolean = uid >= 0 && (uid % PER_USER_RANGE) in appIds
}

/**
 * Decides which vendor radio requests to report and builds the event.
 *
 * A request is reported when its caller is neither this process nor an expected caller. One
 * caller that sends the same request again and again is reported once per [windowNanos]; the
 * repeats inside the window are counted in [suppressed]. The memory of recent reports holds at
 * most [capacity] entries and forgets the oldest one first.
 *
 * Thread-safe: hooked calls arrive on many binder threads.
 */
internal class RilCallerAudit(
    private val ownUid: Int,
    private val nanoClock: () -> Long,
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
    private val windowNanos: Long = DEFAULT_WINDOW_NANOS,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private data class Key(val uid: Int, val channel: ModemClientSeen.Channel, val request: String)

    private val lock = Any()
    private val lastReport = object : LinkedHashMap<Key, Long>(INITIAL_MAP_SIZE, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Long>?): Boolean = size > capacity
    }
    private val seq = AtomicLong(0)
    private val suppressedCount = AtomicLong(0)

    init {
        require(windowNanos > 0) { "windowNanos must be positive" }
        require(capacity > 0) { "capacity must be positive" }
    }

    /** Repeats that were not reported because the same caller sent the same request recently. */
    val suppressed: Long get() = suppressedCount.get()

    /**
     * True when the request from [caller] must be reported now. Records the report time, so a
     * second call inside the window returns false.
     */
    fun shouldReport(caller: Caller, channel: ModemClientSeen.Channel, request: String): Boolean {
        if (caller.uid == ownUid || RilKnownCallers.isKnown(caller.uid)) return false
        val key = Key(caller.uid, channel, request)
        val now = nanoClock()
        synchronized(lock) {
            val last = lastReport[key]
            // Compare the difference, not the values, so that a clock wrap does not break the window.
            if (last != null && (now - last) in 0L until windowNanos) {
                suppressedCount.incrementAndGet()
                return false
            }
            lastReport[key] = now
        }
        return true
    }

    /** The event for one reported request. [processName] may be empty when it is not known. */
    fun event(caller: Caller, channel: ModemClientSeen.Channel, processName: String): NormalizedEvent =
        NormalizedEvent(
            seq = seq.incrementAndGet(),
            ts_elapsed_ns = elapsedNanos().coerceAtLeast(0),
            sim = DEVICE_SIM,
            source = Source.SOURCE_FW,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = HOOK_BACKEND,
            ts_wall_ms = wallMillis(),
            schema_minor = SCHEMA_MINOR,
            modem_client_seen = ModemClientSeen(
                pid = caller.pid,
                uid = caller.uid,
                process_name = processName.take(MAX_PROCESS_NAME),
                channel = channel,
                allow_listed = false,
            ),
        )

    internal companion object {
        const val DEFAULT_WINDOW_NANOS: Long = 60_000_000_000L
        const val DEFAULT_CAPACITY: Int = 128
        const val MAX_PROCESS_NAME: Int = 128
        const val HOOK_BACKEND: String = "hook"
        const val SCHEMA_MINOR: Int = 1
        const val DEVICE_SIM: Int = -1
        private const val INITIAL_MAP_SIZE: Int = 16
        private const val LOAD_FACTOR: Float = 0.75f
    }
}
