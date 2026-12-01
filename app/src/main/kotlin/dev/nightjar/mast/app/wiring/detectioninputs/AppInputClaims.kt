package dev.nightjar.mast.app.wiring.detectioninputs

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.store.api.LocationFixRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.mapNotNull
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Observation capabilities that app parts already serve:
 *
 * - Call state: the call context publishes every framework call change on the bus as a
 *   `CallStateChanged` event. The framework call state has three values (idle, ringing, off hook),
 *   so the alerting state and a call released before it rang cannot be seen: the capability is
 *   degraded, never available. Without the phone permission there are no call events.
 * - Own position: the recorder's location sampler takes satellite fixes, within the user's
 *   Settings, Your data, Use location, and writes them to the store. Each new stored fix is sent on
 *   the bus as a `PositionObserved` event. No second location request is made.
 */
internal object AppInputClaims {
    val CALL_STATE: CapabilityId = CapabilityId("obs.call.precise_state")
    val POSITION: CapabilityId = CapabilityId("obs.loc.position")
    val WIFI_SSID: CapabilityId = CapabilityId("obs.fw.wifi_ssid")

    /** The first line of `cmd wifi status` starts with "Wifi is enabled" or "Wifi is disabled". */
    private const val WIFI_STATUS_MARK: String = "Wifi is"

    /** A stored fix older than this is not the position of the phone now, so it is not sent. */
    const val MAX_FIX_AGE_MS: Long = 15L * 60_000L

    /** Wall time to sequence number: far above the small counters of other app sources. */
    private const val SEQ_PER_MS: Long = 1_000L

    /** Offset inside one millisecond, so this source does not take the numbers of the call publisher. */
    private const val SEQ_OFFSET: Long = 700L

    private const val DEVICE_SIM: Int = -1
    private const val E7: Double = 10_000_000.0
    private const val NANOS_PER_MS: Long = 1_000_000L

    /** The backend name of events that the app makes. */
    const val BACKEND: String = "app"

    fun callState(phonePermission: Boolean): Availability =
        probed(CALL_STATE, if (phonePermission) AvailabilityStatus.DEGRADED else AvailabilityStatus.NEEDS_PERMISSION)

    /**
     * The Wi-Fi SSID through the root shell (`cmd wifi status`, the same read as the trusted Wi-Fi
     * check). Available when the shell ran and gave the Wi-Fi status, degraded when it ran without
     * a status line, not verified when it did not run (no root).
     */
    fun wifiSsid(result: BridgeLauncher.ShellResult?): Availability = when {
        result == null || result.exitCode != 0 -> notVerified()
        result.stdout.contains(WIFI_STATUS_MARK, ignoreCase = true) -> probed(WIFI_SSID, AvailabilityStatus.AVAILABLE)
        else -> probed(WIFI_SSID, AvailabilityStatus.DEGRADED)
    }

    fun position(useLocation: Boolean, locationPermission: Boolean): Availability = when {
        !useLocation -> probed(POSITION, AvailabilityStatus.UNAVAILABLE)
        !locationPermission -> probed(POSITION, AvailabilityStatus.NEEDS_PERMISSION)
        else -> probed(POSITION, AvailabilityStatus.AVAILABLE)
    }

    /**
     * The `PositionObserved` events of the stored fixes in [latest]: one event per new fix. A fix
     * that is older than [MAX_FIX_AGE_MS] when it comes (for example the last fix of an earlier
     * run), or that is not a valid position, is not sent.
     */
    fun positionEvents(latest: Flow<LocationFixRow?>, wallMs: () -> Long, elapsedNs: () -> Long): Flow<NormalizedEvent> {
        val sequence = SequenceCounter()
        return latest
            .filterNotNull()
            .distinctUntilChanged { a, b -> a.id == b.id && a.tsMs == b.tsMs }
            .mapNotNull { row -> positionEvent(row, wallMs(), elapsedNs(), sequence) }
    }

    /** The event for [row] at wall time [nowMs] and elapsed time [nowNs], or null when it is not sent. */
    internal fun positionEvent(row: LocationFixRow, nowMs: Long, nowNs: Long, sequence: SequenceCounter): NormalizedEvent? {
        val valid = row.tsMs > 0 && row.lat.isFinite() && row.lon.isFinite() &&
            row.lat in -90.0..90.0 && row.lon in -180.0..180.0
        if (!valid) return null
        val ageMs = nowMs - row.tsMs
        if (ageMs > MAX_FIX_AGE_MS) return null
        val clampedAgeMs = ageMs.coerceIn(0L, (nowNs / NANOS_PER_MS).coerceAtLeast(0L))
        return NormalizedEvent(
            seq = sequence.next(row.tsMs),
            ts_elapsed_ns = (nowNs - clampedAgeMs * NANOS_PER_MS).coerceAtLeast(0L),
            sim = DEVICE_SIM,
            source = Source.SOURCE_APP,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = BACKEND,
            ts_wall_ms = row.tsMs,
            position_observed = PositionObserved(
                provider = PositionObserved.Provider.PROVIDER_GNSS,
                lat_e7 = (row.lat * E7).roundToLong().toInt(),
                lon_e7 = (row.lon * E7).roundToLong().toInt(),
                accuracy_m = row.accM?.takeIf { it.isFinite() && it >= 0 }?.roundToInt() ?: 0,
                valid = true,
            ),
        )
    }

    /** Sequence numbers from the wall time that never go back. */
    internal class SequenceCounter {
        private var last = 0L

        @Synchronized
        fun next(wallMs: Long): Long {
            val base = if (wallMs > (Long.MAX_VALUE - SEQ_OFFSET) / SEQ_PER_MS) Long.MAX_VALUE else wallMs * SEQ_PER_MS + SEQ_OFFSET
            last = if (last == Long.MAX_VALUE) last else maxOf(last + 1, base)
            return last
        }
    }
}
