package dev.nightjar.mast.policy.lockdown.here

import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.policy.R
import dev.nightjar.mast.policy.lockdown.session.LockdownController
import dev.nightjar.mast.policy.lockdown.session.LockdownOutcome
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceFix
import dev.nightjar.mast.policy.triggers.place.PlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.PlacePermission
import dev.nightjar.mast.policy.triggers.place.PlaceProximitySource
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.policy.triggers.place.states
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Why "Here" is not offered. The Lockdown sheet shows the text of the reason: [reasonKey] is its
 * string resource key in `strings_lockdown_here.xml`.
 */
enum class HereUnavailableReason(val reasonKey: String) {
    /** The app has no location permission. */
    NO_PERMISSION("policy_lockdown_here_no_permission"),

    /** No satellite fix came within [HereEndCondition.FIX_TIMEOUT_MS]. */
    NO_FIX("policy_lockdown_here_no_fix"),

    /** The fix was not accurate enough, or an app made it up. */
    POOR_FIX("policy_lockdown_here_poor_fix"),
}

/** The string resource of the reason text, the resource that [HereUnavailableReason.reasonKey] names. */
val HereUnavailableReason.textRes: Int
    get() = when (this) {
        HereUnavailableReason.NO_PERMISSION -> R.string.policy_lockdown_here_no_permission
        HereUnavailableReason.NO_FIX -> R.string.policy_lockdown_here_no_fix
        HereUnavailableReason.POOR_FIX -> R.string.policy_lockdown_here_poor_fix
    }

/** Whether a Lockdown can use the end condition "Here". */
sealed interface HereAvailability {
    /** No check ran yet. "Here" is not offered until a check finds a fix. */
    data object Unknown : HereAvailability

    /** A check runs now. */
    data object Checking : HereAvailability

    /**
     * "Here" can be offered. [placeKey] names the ad-hoc place of the fix.
     *
     * @property fixElapsedNs The elapsed time of the fix, for the freshness check.
     */
    data class Available(val placeKey: String, val fixElapsedNs: Long) : HereAvailability

    /** "Here" is not offered, for [reason]. */
    data class Unavailable(val reason: HereUnavailableReason) : HereAvailability
}

/**
 * The end condition "Here" of a Lockdown.
 *
 * - [check] asks the satellite provider for one fix. A fix with a known accuracy of at most
 *   [Place.MAX_FIX_ACCURACY_M] that no app made up becomes the ad-hoc place: a circle of
 *   [Place.DEFAULT_RADIUS_M] around it. Without such a fix within [FIX_TIMEOUT_MS], "Here" is
 *   unavailable with a reason and the Lockdown sheet does not offer it. The network location
 *   provider and any geocoder are never used.
 * - [placeKey] gives the place key for the Lockdown session: the last ad-hoc place when its fix is
 *   at most [FRESH_NS] old, else the result of a new check. Bind it to the session's
 *   current place key.
 * - [start] watches the sessions. While a "Here" Lockdown is active, it holds one system proximity
 *   alert for its place and does nothing else: no timer, no fix polling and no satellite request.
 *   When the system reports that the phone left the place, it ends that Lockdown. With no "Here"
 *   Lockdown nothing is registered.
 * - Without location (the permission is gone), nothing ends: the Lockdown stays on until the user
 *   stops it. Protection never ends without an exit from the system. The alert starts again when
 *   the permission comes back.
 *
 * The place key holds the centre of the ad-hoc place, so the watch also works after a restart from
 * the stored session alone. The key stays on the phone in the policy state. It is never logged.
 *
 * @param location The satellite fix for a check.
 * @param proximity The system proximity alerts, for the exit.
 * @param permission The location permission.
 * @param controller The Lockdown sessions.
 * @param clock The elapsed clock, for the freshness of a check result.
 */
class HereEndCondition(
    private val location: PlaceLocationSource,
    private val proximity: PlaceProximitySource,
    private val permission: PlacePermission,
    private val controller: LockdownController,
    private val clock: PolicyClock,
) {
    private val checkMutex = Mutex()
    private val state = MutableStateFlow<HereAvailability>(HereAvailability.Unknown)

    /** Whether "Here" can be offered now. */
    val availability: StateFlow<HereAvailability> = state.asStateFlow()

    /** Asks for one satellite fix and updates [availability]. Checks run one at a time. */
    suspend fun check(): HereAvailability = checkMutex.withLock {
        state.value = HereAvailability.Checking
        val result = capture()
        state.value = result
        result
    }

    /**
     * The place key of the current position for a "Here" Lockdown, or null when "Here" is not
     * available. A null key makes the session use "Until I stop", so the Lockdown never ends early.
     */
    suspend fun placeKey(): String? {
        val last = state.value
        if (last is HereAvailability.Available && clock.elapsedNs() - last.fixElapsedNs in 0..FRESH_NS) {
            return last.placeKey
        }
        return (check() as? HereAvailability.Available)?.placeKey
    }

    /** Watches the "Here" Lockdowns in [scope] and ends each one when the phone leaves its place. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        controller.sessions
            .map { sessions -> herePlaces(sessions.values) }
            .distinctUntilChanged()
            .collectLatest { places -> if (places.isNotEmpty()) watch(places) }
    }

    private suspend fun capture(): HereAvailability {
        if (!grantedSafely()) return HereAvailability.Unavailable(HereUnavailableReason.NO_PERMISSION)
        val fix = try {
            location.currentFix(FIX_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            return HereAvailability.Unavailable(HereUnavailableReason.NO_PERMISSION)
        } catch (e: Exception) {
            NjLog.w(TAG, "The satellite fix for Here failed.", e)
            null
        } ?: return HereAvailability.Unavailable(HereUnavailableReason.NO_FIX)
        val key = keyOf(fix) ?: return HereAvailability.Unavailable(HereUnavailableReason.POOR_FIX)
        return HereAvailability.Available(key, fix.elapsedNs)
    }

    /**
     * Runs until cancelled: one system proximity alert per place. It runs only while the location
     * permission is granted, and starts again when the permission comes back.
     */
    private suspend fun watch(places: List<Place>) {
        permission.states().collectLatest { granted ->
            if (!granted) return@collectLatest
            try {
                proximity.transitions(places).collect { transition ->
                    if (!transition.entering) endLockdown(transition.placeId)
                }
            } catch (e: SecurityException) {
                // The next change of the permission starts the alert again.
                NjLog.w(TAG, "The proximity alert for Here was refused.", e)
            }
        }
    }

    /** Ends the Lockdowns of the place [key]. A failure is reported; the next exit tries again. */
    private suspend fun endLockdown(key: String) {
        val results = try {
            controller.placeExited(key)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The Here Lockdown cannot end now.", e)
            return
        }
        if (results.any { it.outcome == LockdownOutcome.NOT_SAVED }) {
            NjLog.w(TAG, "The end of the Here Lockdown was not saved.")
        }
    }

    private fun grantedSafely(): Boolean = try {
        permission.granted()
    } catch (e: RuntimeException) {
        false
    }

    companion object {
        /** How long a check waits for a satellite fix. */
        const val FIX_TIMEOUT_MS: Long = 30_000L

        /** A check result this old or newer is used for a new "Here" Lockdown without a new fix. */
        const val FRESH_NS: Long = 2L * 60 * 1_000_000_000

        private const val PREFIX = "here_"
        private const val NEGATIVE = "m"
        private const val SCALE = 100_000.0
        private const val TAG = "HereEndCondition"
        private val KEY = Regex("^here_(m?)(\\d{1,8})_(m?)(\\d{1,8})$")

        /**
         * The place key of [fix]: its centre in 1/100000 degrees, or null when the fix cannot be a
         * place (accuracy unknown or above the limit, made up by an app, position not valid).
         */
        fun keyOf(fix: PlaceFix): String? {
            val accuracy = fix.accuracyM ?: return null
            if (fix.mock || !accuracy.isFinite() || accuracy < 0.0 || accuracy > Place.MAX_FIX_ACCURACY_M) return null
            if (!fix.lat.isFinite() || !fix.lon.isFinite() || abs(fix.lat) > MAX_LAT || abs(fix.lon) > MAX_LON) return null
            return PREFIX + part(fix.lat) + "_" + part(fix.lon)
        }

        /** The ad-hoc place of [key], or null when [key] is not a "Here" place key. */
        fun placeOf(key: String): Place? {
            val match = KEY.matchEntire(key) ?: return null
            val lat = value(match.groupValues.getOrNull(1), match.groupValues.getOrNull(2)) ?: return null
            val lon = value(match.groupValues.getOrNull(3), match.groupValues.getOrNull(4)) ?: return null
            if (abs(lat) > MAX_LAT || abs(lon) > MAX_LON) return null
            return Place(key, lat, lon, Place.DEFAULT_RADIUS_M, PlaceTarget.ToLevel(Level.LOCKDOWN))
        }

        /** The ad-hoc places of the active "Here" Lockdowns, one per key, sorted by key. */
        fun herePlaces(sessions: Collection<ActiveLockdown>): List<Place> = sessions
            .filter { it.end == LockdownEnd.HERE }
            .mapNotNull { it.placeKey }
            .distinct()
            .sorted()
            .mapNotNull { placeOf(it) }

        private fun part(degrees: Double): String {
            val scaled = (degrees * SCALE).roundToLong()
            return if (scaled < 0) NEGATIVE + (-scaled) else scaled.toString()
        }

        private fun value(sign: String?, digits: String?): Double? {
            val magnitude = digits?.toLongOrNull() ?: return null
            val v = magnitude / SCALE
            return if (sign == NEGATIVE) -v else v
        }

        private const val MAX_LAT = 90.0
        private const val MAX_LON = 180.0
    }
}
