package dev.nightjar.mast.recorder.location

import dev.nightjar.mast.core.api.service.platform.PrefCodec
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** The location preferences of the recorder. */
object LocationPrefs {
    /**
     * Settings, Your data, Use location. When it is off, the recorder makes no location request and
     * writes no fix. The location permission is a second gate.
     */
    val USE_LOCATION: PrefKey<Boolean> = PrefKey("recorder.use_location", true, PrefCodec.BOOLEAN)
}

/**
 * Records location fixes into `location_fixes`. It owns no satellite request that runs for a
 * long time.
 *
 * - It records only while the location permission is granted and [LocationPrefs.USE_LOCATION] is
 *   on. Otherwise it makes no request and writes no row.
 * - It asks only [FixProvider.GPS] and [FixProvider.PASSIVE]. Of the passive fixes it keeps only
 *   those that the `gps` provider made. A mock fix and a fix with a position that is not valid are
 *   discarded.
 * - The passive request runs while recording is on. It turns on no receiver: it only gets the fixes
 *   that other apps cause, and the fixes of the map while the map is on the screen. It asks at most
 *   one fix per [PASSIVE_INTERVAL_MS] and [PASSIVE_MIN_DISTANCE_M], so a navigation app at 1 Hz does
 *   not wake NightJar each second.
 * - The satellite receiver turns on for [requestFix] only: one fix, on request of the tower
 *   position step. No continuous satellite request exists here. The map screen is the only owner of
 *   a continuous request, and only while it is visible.
 *
 * The fixes stay on the phone.
 */
@Singleton
class LocationSampler @Inject constructor(
    private val source: SatelliteLocationSource,
    private val permission: LocationPermission,
    private val prefs: PreferenceStore,
    private val writer: LocationFixWriter,
) : RecorderComponent {

    override val name: String = "location_sampler"

    private val lock = Mutex()
    private var lastWrittenNs: Long? = null
    private val discardedFixes = AtomicLong(0L)
    private val droppedRows = AtomicLong(0L)
    private val permissionErrors = AtomicLong(0L)

    /** How many fixes were discarded (not from GPS, mock, or not valid). */
    val discarded: Long get() = discardedFixes.get()

    /** How many rows the writer dropped. */
    val dropped: Long get() = droppedRows.get()

    /** How often a request failed because the permission was missing. */
    val securityErrors: Long get() = permissionErrors.get()

    override suspend fun run() {
        combine(prefs.get(LocationPrefs.USE_LOCATION), permissionStates()) { on, granted -> on && granted }
            .distinctUntilChanged()
            .collectLatest { active -> if (active) record() }
    }

    /**
     * Asks for one fresh satellite fix and records it. Returns true when a row was offered to the
     * writer. Nothing happens, and no receiver turns on, while recording is off or the permission is
     * missing. The caller decides when a fix is needed: the tower position step asks only when the
     * serving cell changes to a cell without a position and the last fix is old.
     */
    suspend fun requestFix(): Boolean {
        if (!prefs.get(LocationPrefs.USE_LOCATION).first() || !granted()) return false
        val fix = try {
            source.currentFix(ONE_FIX_TIMEOUT_MS)
        } catch (error: CancellationException) {
            throw error
        } catch (_: SecurityException) {
            permissionErrors.incrementAndGet()
            null
        } ?: return false
        return onFix(fix, FixProvider.GPS)
    }

    /** The permission state now, and again at each change that the system reports. */
    private fun permissionStates(): Flow<Boolean> = permission.changes().onStart { emit(Unit) }.map { granted() }

    /** Waits for the next change of the permission. */
    private suspend fun awaitPermissionChange() {
        permission.changes().first()
    }

    private fun granted(): Boolean = try {
        permission.granted()
    } catch (_: RuntimeException) {
        // A permission state that cannot be read counts as not granted.
        false
    }

    private suspend fun record() {
        while (true) {
            if (!granted()) {
                awaitPermissionChange()
                continue
            }
            try {
                source.fixes(FixProvider.PASSIVE, PASSIVE_INTERVAL_MS).collect { onFix(it, FixProvider.PASSIVE) }
                return
            } catch (error: CancellationException) {
                throw error
            } catch (_: SecurityException) {
                // The permission went away during the request. Ask again when it changes.
                permissionErrors.incrementAndGet()
                awaitPermissionChange()
            }
        }
    }

    /** Handles one fix that [via] delivered. Returns true when a row went to the writer. Public for tests. */
    suspend fun onFix(raw: RawFix, via: FixProvider): Boolean {
        if (!acceptable(raw)) {
            discardedFixes.incrementAndGet()
            return false
        }
        // An accuracy or a speed that is not a finite value of zero or more is not known.
        val fix = raw.copy(
            accM = raw.accM?.takeIf { it.isFinite() && it >= 0 },
            speedMps = raw.speedMps?.takeIf { it.isFinite() && it >= 0 },
        )
        val row = lock.withLock {
            val last = lastWrittenNs
            val minGapNs = PASSIVE_INTERVAL_MS * NS_PER_MS * WRITE_GAP_PERCENT / 100
            // A fix of the one-shot request is always new information: it is the reason for the request.
            // A fix much older than the last row is from a new boot: the series starts again.
            val newBoot = last != null && last - fix.elapsedNs >= REORDER_LIMIT_NS
            val spaced = via == FixProvider.GPS || last == null || newBoot || fix.elapsedNs - last >= minGapNs
            val late = last != null && fix.elapsedNs < last && last - fix.elapsedNs < REORDER_LIMIT_NS
            if (!spaced || late) return@withLock null
            lastWrittenNs = fix.elapsedNs
            LocationFix(
                tsMs = fix.wallMs,
                lat = fix.lat,
                lon = fix.lon,
                accM = fix.accM,
                speedMps = fix.speedMps,
                provider = if (via == FixProvider.GPS) ROW_GPS else ROW_PASSIVE,
                moving = fix.speedMps != null && fix.speedMps >= MOVING_SPEED_MPS,
            )
        } ?: return false
        if (!writer.offer(row)) {
            droppedRows.incrementAndGet()
            return false
        }
        return true
    }

    private fun acceptable(fix: RawFix): Boolean =
        fix.provider == LOCATION_GPS &&
            !fix.mock &&
            fix.lat.isFinite() && fix.lon.isFinite() &&
            fix.lat in -90.0..90.0 && fix.lon in -180.0..180.0 &&
            !(fix.lat == 0.0 && fix.lon == 0.0) &&
            fix.wallMs > 0

    companion object {
        /** The interval asked of the passive provider: 30 s. */
        const val PASSIVE_INTERVAL_MS: Long = 30_000L

        /** The distance asked of the passive provider, in metres. */
        const val PASSIVE_MIN_DISTANCE_M: Float = 25f

        /** How long [requestFix] waits for the satellite fix. */
        const val ONE_FIX_TIMEOUT_MS: Long = 30_000L

        /** The row provider of a fix from the one-shot request. */
        const val ROW_GPS: String = "gps"

        /** The row provider of a GPS fix that came through the passive request. */
        const val ROW_PASSIVE: String = "passive"

        /** A fix at this ground speed or more is marked as moving. */
        const val MOVING_SPEED_MPS: Double = 1.0

        private val LOCATION_GPS: String = FixProvider.GPS.androidName
        private const val NS_PER_MS = 1_000_000L

        /** A passive row is written when this part of the interval has gone since the last row. */
        private const val WRITE_GAP_PERCENT = 90L

        /** A fix this much older than the last row is a late copy. An older one means a new boot. */
        private const val REORDER_LIMIT_NS = 3_600_000_000_000L
    }
}
