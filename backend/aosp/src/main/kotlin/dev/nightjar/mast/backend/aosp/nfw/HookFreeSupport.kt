package dev.nightjar.mast.backend.aosp.nfw

import android.os.SystemClock
import android.telephony.SubscriptionManager
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import kotlin.time.Duration

// Shared by the hook-free collectors (non-framework location and carrier config).
// Each collector reads one framework API that an app with root can reach
// without hooks, and reports through its probe whether that API answered on this phone.

/**
 * What a hook-free framework source answered when the collector probed it.
 */
public enum class HookFreeAccess {
    /** The framework API answered on this phone. It can supply events without hooks. */
    EXPOSED,

    /**
     * The framework API refused access, is missing on this phone, or does not exist for apps.
     * Only the LSPosed module can supply these events.
     */
    NOT_EXPOSED,

    /**
     * The probe did not get data: a timeout, an error, or a broadcast source that the app may
     * receive but that has not delivered anything yet.
     */
    UNKNOWN,
}

/**
 * Returns the availability of [capability] for a probe result.
 *
 * Only [HookFreeAccess.EXPOSED] gives the capability ("provides"): the framework API returned
 * data on this phone. Every other result names the LSPosed module as the way to get the
 * capability. [HookFreeAccess.NOT_EXPOSED] is a probed fact. [HookFreeAccess.UNKNOWN] stays
 * unverified, because the probe did not get an answer that proves either result.
 */
public fun hookFreeAvailability(capability: CapabilityId, access: HookFreeAccess): Availability = when (access) {
    HookFreeAccess.EXPOSED -> Availability(
        status = AvailabilityStatus.AVAILABLE,
        reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )
    HookFreeAccess.NOT_EXPOSED -> Availability(
        status = AvailabilityStatus.NEEDS_INSTALL,
        reasonKey = CapabilityReasons.NEEDS_LSPOSED,
        requiredLevel = InstallLevel.L3,
        confidence = AvailabilityConfidence.PROBED,
    )
    HookFreeAccess.UNKNOWN -> Availability(
        status = AvailabilityStatus.UNVERIFIED,
        reasonKey = CapabilityReasons.NEEDS_LSPOSED,
        requiredLevel = InstallLevel.L3,
        confidence = AvailabilityConfidence.INFERRED,
    )
}

/** The backend name that every AOSP event carries. */
public const val AOSP_BACKEND: String = "aosp"

/** The minor version of the event schema that the hook-free collectors write. */
public const val HOOK_FREE_SCHEMA_MINOR: Int = 1

/**
 * Builds the envelope of each event that one collector publishes.
 *
 * @property source The source of every event of the collector.
 * @property nextSeq Returns the next sequence number. The sequence is monotonic per backend and
 *   source, and several AOSP collectors share the source FW, so the AOSP provider gives one
 *   counter per source to every collector of that source.
 * @property elapsedNanos The elapsed-realtime clock in nanoseconds.
 * @property wallMillis The wall clock in milliseconds.
 */
public class EventStamper(
    private val source: Source,
    private val nextSeq: () -> Long,
    private val elapsedNanos: () -> Long = SystemClock::elapsedRealtimeNanos,
    private val wallMillis: () -> Long = System::currentTimeMillis,
) {
    /**
     * Returns an event with the envelope set and no body. [sim] is the logical SIM slot, or -1 for
     * a device-wide event.
     *
     * [wallMs] is the wall-clock time at which the source says the fact happened, or null for
     * now. When it is set, the elapsed-realtime time is moved back by the same age:
     * `elapsed now - (wall now - wallMs)`. The age is clamped to the range from 0 to the elapsed
     * time since boot, so a time in the future gives now and a very old time gives the boot time.
     */
    public fun envelope(sim: Int, wallMs: Long? = null): NormalizedEvent {
        val elapsedNow = elapsedNanos().coerceAtLeast(0)
        val wallNow = wallMillis()
        val elapsed = if (wallMs == null) {
            elapsedNow
        } else {
            val maxAgeMs = elapsedNow / NANOS_PER_MILLI
            // wallMs is before wallNow here, so the true age is positive. A negative difference
            // means that the subtraction overflowed (for example wallMs = Long.MIN_VALUE): the age
            // is then larger than any boot time, so it is clamped to the maximum.
            val ageMs = when {
                wallMs >= wallNow -> 0L
                wallNow - wallMs < 0L -> maxAgeMs
                else -> (wallNow - wallMs).coerceAtMost(maxAgeMs)
            }
            elapsedNow - ageMs * NANOS_PER_MILLI
        }
        return NormalizedEvent(
            seq = nextSeq(),
            ts_elapsed_ns = elapsed,
            sim = if (sim >= 0) sim else DEVICE_SIM,
            source = source,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = AOSP_BACKEND,
            ts_wall_ms = wallMs ?: wallNow,
            schema_minor = HOOK_FREE_SCHEMA_MINOR,
        )
    }

    private companion object {
        const val DEVICE_SIM: Int = -1
        const val NANOS_PER_MILLI: Long = 1_000_000L
    }
}

/**
 * Masks an identifier for display: keeps the last 4 digits and replaces the other digits with
 * `*`. Text without digits is kept as it is, because it is a name and not a number.
 */
public fun maskDigits(value: String?): String {
    val text = value?.trim().orEmpty()
    val digitCount = text.count { it.isDigit() }
    if (digitCount == 0) return text
    var digitsToHide = digitCount - KEPT_DIGITS
    val out = StringBuilder(text.length)
    for (ch in text) {
        if (ch.isDigit() && digitsToHide > 0) {
            out.append('*')
            digitsToHide--
        } else {
            out.append(ch)
        }
    }
    return out.toString()
}

private const val KEPT_DIGITS: Int = 4

/**
 * Drops a record that repeats a recent record with the same key. Framework sources sometimes
 * deliver one fact twice (a repeated broadcast or callback). Two records with the same key count
 * as one when they are less than [windowNanos] apart, in either order, so a late duplicate that
 * arrives out of order is dropped too. The filter keeps at most [capacity] keys.
 *
 * One instance serves one collection of an event flow. It is not thread-safe.
 */
public class RecentDuplicateFilter<K : Any>(
    private val windowNanos: Long,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val recent = ArrayDeque<Pair<K, Long>>()

    init {
        require(windowNanos > 0) { "The duplicate window must be positive: $windowNanos" }
        require(capacity > 0) { "The duplicate filter capacity must be positive: $capacity" }
    }

    /** Returns true when [key] at [atNanos] repeats a recent record. Else it records [key]. */
    public fun isDuplicate(key: K, atNanos: Long): Boolean {
        val at = atNanos.coerceAtLeast(0)
        recent.removeAll { (_, seenAt) -> distance(at, seenAt) >= windowNanos }
        if (recent.any { (seenKey, _) -> seenKey == key }) return true
        recent.addLast(key to at)
        while (recent.size > capacity) recent.removeFirst()
        return false
    }

    private fun distance(a: Long, b: Long): Long = if (a >= b) a - b else b - a

    private companion object {
        const val DEFAULT_CAPACITY: Int = 64
    }
}

/**
 * Runs a source probe with a time limit. A timeout or an error gives [HookFreeAccess.UNKNOWN]: the
 * probe did not get an answer. A security error means the framework refused access, which gives
 * [HookFreeAccess.NOT_EXPOSED]. Cancellation of the caller is passed on.
 */
public suspend fun probeSource(timeout: Duration, probe: suspend () -> HookFreeAccess): HookFreeAccess = try {
    withTimeout(timeout) { probe() }
} catch (e: TimeoutCancellationException) {
    HookFreeAccess.UNKNOWN
} catch (e: CancellationException) {
    throw e
} catch (e: SecurityException) {
    HookFreeAccess.NOT_EXPOSED
} catch (e: RuntimeException) {
    HookFreeAccess.UNKNOWN
}

/**
 * Returns the logical SIM slot of subscription [subscriptionId], or null when the subscription is
 * not active or the id is invalid. This is the default slot lookup of the hook-free collectors.
 */
public fun frameworkSlotOfSubscription(subscriptionId: Int): Int? {
    if (subscriptionId < 0) return null
    return SubscriptionManager.getSlotIndex(subscriptionId).takeIf { it >= 0 }
}
