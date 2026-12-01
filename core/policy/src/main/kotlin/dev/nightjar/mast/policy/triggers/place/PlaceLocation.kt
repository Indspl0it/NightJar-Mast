package dev.nightjar.mast.policy.triggers.place

import android.app.AppOpsManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.CancellationSignal
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One location fix.
 *
 * @property accuracyM the horizontal accuracy in metres, or null when not known.
 * @property elapsedNs the fix time on the elapsed clock.
 * @property wallMs the fix time, UTC epoch milliseconds.
 * @property provider the provider that made the fix.
 * @property mock true when an app made the fix up. A place is never made from such a fix.
 */
data class PlaceFix(
    val lat: Double,
    val lon: Double,
    val accuracyM: Double?,
    val elapsedNs: Long,
    val wallMs: Long,
    val provider: String,
    val mock: Boolean = false,
)

/**
 * One satellite fix, asked on demand. The network and fused providers are never asked: they can
 * send cell and Wi-Fi data to a third party. No geocoder is used.
 */
interface PlaceLocationSource {
    /**
     * One new satellite fix, or null when none comes within [timeoutMs] or the phone has no
     * satellite provider. It never gives the last known location.
     *
     * @throws SecurityException when the location permission is missing.
     */
    suspend fun currentFix(timeoutMs: Long): PlaceFix?
}

/** A place that the phone entered or left, as the system reports it. */
data class PlaceTransition(val placeId: String, val entering: Boolean)

/**
 * The system's proximity alerts. The system watches the places and tells the app at each enter and
 * each exit, so the app does no fix polling and no geofence maths. A place that the phone is
 * inside when the alert starts is reported as entered.
 */
interface PlaceProximitySource {
    /**
     * The enters and exits of [places]. One alert is registered per place when the collection
     * starts and removed when it ends. With no place nothing is registered.
     *
     * @throws SecurityException when the location permission is missing.
     */
    fun transitions(places: List<Place>): Flow<PlaceTransition>
}

/** Tells if the app may read the location in the background. */
fun interface PlacePermission {
    fun granted(): Boolean

    /**
     * Emits at each change of the permission, so a reader does not ask again and again. Cold. The
     * default never emits.
     */
    fun changes(): Flow<Unit> = emptyFlow()
}

/** The permission state now, and again at each change that the system reports. */
internal fun PlacePermission.states(): Flow<Boolean> = changes()
    .onStart { emit(Unit) }
    .map {
        try {
            granted()
        } catch (_: RuntimeException) {
            // A permission state that cannot be read counts as not granted.
            false
        }
    }
    .distinctUntilChanged()

/** [PlacePermission] from the platform permission state: precise and background location. */
class AndroidPlacePermission(private val context: Context) : PlacePermission {
    override fun granted(): Boolean =
        has(Manifest.permission.ACCESS_FINE_LOCATION) && has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    /** The system tells the app at each change of a location operation (the permission or its mode). */
    override fun changes(): Flow<Unit> = callbackFlow {
        val ops = context.getSystemService(AppOpsManager::class.java)
        if (ops == null) {
            close()
            return@callbackFlow
        }
        val listener = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
        ops.startWatchingMode(AppOpsManager.OPSTR_FINE_LOCATION, context.packageName, listener)
        ops.startWatchingMode(AppOpsManager.OPSTR_COARSE_LOCATION, context.packageName, listener)
        awaitClose { ops.stopWatchingMode(listener) }
    }.conflate()

    private fun has(permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
}

/** [PlaceLocationSource] on [LocationManager]. It never reads the last known location. */
class AndroidPlaceLocationSource(
    private val context: Context,
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nj-place").apply { isDaemon = true }
    },
) : PlaceLocationSource {

    private val manager: LocationManager? = context.getSystemService(LocationManager::class.java)

    override suspend fun currentFix(timeoutMs: Long): PlaceFix? {
        val manager = manager ?: return null
        if (LocationManager.GPS_PROVIDER !in manager.allProviders) return null
        // The check sits in this method so that lint and a reader see it next to the call.
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            NjLog.w(PLACE_LOCATION_TAG, "No satellite fix: the location permission is not granted. The place is not known.")
            throw SecurityException(NO_LOCATION_PERMISSION)
        }
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                try {
                    manager.getCurrentLocation(LocationManager.GPS_PROVIDER, signal, executor) { location ->
                        if (continuation.isActive) continuation.resume(location?.let { toFix(it) })
                    }
                } catch (e: SecurityException) {
                    NjLog.w(PLACE_LOCATION_TAG, "No satellite fix: the system refused the location read. The place is not known.", e)
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        }
    }

    private fun toFix(location: Location): PlaceFix? {
        val provider = location.provider ?: return null
        return PlaceFix(
            lat = location.latitude,
            lon = location.longitude,
            accuracyM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            elapsedNs = location.elapsedRealtimeNanos,
            wallMs = location.time,
            provider = provider,
            mock = location.isMock,
        )
    }
}

/** The enter and exit broadcasts of the system alerts, passed on inside the app process. */
internal object PlaceProximityEvents {
    val events = kotlinx.coroutines.flow.MutableSharedFlow<PlaceTransition>(extraBufferCapacity = 64)
}

/**
 * Receives the system proximity alerts. It is in the manifest, so an alert wakes the app after a
 * process death. A transition that comes while nobody collects is dropped: the next registration
 * reads the newest passive fix and sets the state from it.
 */
class PlaceProximityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(AndroidPlaceProximitySource.EXTRA_PLACE_ID) ?: return
        val entering = intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, false)
        PlaceProximityEvents.events.tryEmit(PlaceTransition(id, entering))
    }
}

/** One position, for the start state of the places. */
internal data class PassivePoint(val lat: Double, val lon: Double)

/** The calls of the system that the registration needs. The platform class and the tests implement it. */
internal interface ProximityAlerts {
    /** The ids of the places whose alerts a run left registered. */
    fun registeredIds(): Set<String>

    /** Remembers which place ids have an alert now. */
    fun rememberIds(ids: Set<String>)

    fun add(place: Place)

    fun remove(placeId: String)

    /** The newest passive fix that no app made up, or null when there is none. */
    fun newestPassivePoint(): PassivePoint?
}

/**
 * The registration of the alerts of the current places. At each start the alerts of the earlier
 * run, and of deleted places, are removed first. Then each place gets one alert, and the state of
 * each place is set from the newest passive fix: inside is entered, outside is exited, and with
 * no fix nothing is said until the first alert.
 */
internal class PlaceAlertRegistration(private val alerts: ProximityAlerts) {

    /** Removes the old alerts, registers [places] and returns the start transitions. */
    fun start(places: List<Place>): List<PlaceTransition> {
        stop()
        if (places.isEmpty()) return emptyList()
        places.forEach { alerts.add(it) }
        alerts.rememberIds(places.map { it.id }.toSet())
        val point = alerts.newestPassivePoint() ?: return emptyList()
        return places.map { place -> PlaceTransition(place.id, entering = place.contains(point.lat, point.lon)) }
    }

    /** Removes every alert that is registered. */
    fun stop() {
        alerts.registeredIds().forEach { alerts.remove(it) }
        alerts.rememberIds(emptySet())
    }
}

/**
 * [PlaceProximitySource] on the system proximity alerts of [LocationManager]. Each place has one
 * alert with a stable request code and an explicit pending intent to [PlaceProximityReceiver].
 */
class AndroidPlaceProximitySource(private val context: Context) : PlaceProximitySource {

    private val manager: LocationManager? = context.getSystemService(LocationManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val platform = object : ProximityAlerts {
        override fun registeredIds(): Set<String> = prefs.getStringSet(KEY_IDS, emptySet()).orEmpty().toSet()

        override fun rememberIds(ids: Set<String>) {
            prefs.edit().putStringSet(KEY_IDS, ids).apply()
        }

        @Suppress("DEPRECATION")
        override fun add(place: Place) {
            // The check sits in this method so that lint and a reader see it next to the call.
            if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
            ) {
                NjLog.w(PLACE_LOCATION_TAG, "No proximity alert added: the location permission is not granted.")
                throw SecurityException(NO_LOCATION_PERMISSION)
            }
            try {
                manager?.addProximityAlert(place.lat, place.lon, place.radiusM.toFloat(), NO_EXPIRY, pending(place.id, create = true)!!)
            } catch (e: SecurityException) {
                NjLog.w(PLACE_LOCATION_TAG, "No proximity alert added: the system refused it.", e)
                throw e
            }
        }

        @Suppress("DEPRECATION")
        override fun remove(placeId: String) {
            val alert = pending(placeId, create = false) ?: return
            manager?.removeProximityAlert(alert)
            alert.cancel()
        }

        override fun newestPassivePoint(): PassivePoint? {
            val fix = try {
                manager?.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
            } catch (_: SecurityException) {
                null
            } ?: return null
            return if (fix.isMock) null else PassivePoint(fix.latitude, fix.longitude)
        }
    }

    override fun transitions(places: List<Place>): Flow<PlaceTransition> = callbackFlow {
        val registration = PlaceAlertRegistration(platform)
        if (manager == null || places.isEmpty()) {
            // Alerts of an earlier run, or of places that are now deleted, go first.
            if (manager != null) registration.stop()
            awaitClose { }
            return@callbackFlow
        }
        // A SecurityException goes to the collector: the permission is missing.
        requireLocationPermission(context)
        val job = launch { PlaceProximityEvents.events.collect { trySend(it) } }
        val initial = try {
            registration.start(places)
        } catch (e: SecurityException) {
            job.cancel()
            registration.stop()
            close(e)
            return@callbackFlow
        }
        initial.forEach { trySend(it) }
        awaitClose {
            job.cancel()
            registration.stop()
        }
    }

    /** The pending intent of one place: a stable request code and a data address that is its own. */
    private fun pending(placeId: String, create: Boolean): PendingIntent? {
        val intent = Intent(context, PlaceProximityReceiver::class.java)
            .setData(Uri.fromParts(SCHEME, placeId, null))
            .putExtra(EXTRA_PLACE_ID, placeId)
        // The system adds the enter or exit flag to the intent, so the intent must be mutable.
        val flags = PendingIntent.FLAG_MUTABLE or
            if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE
        return PendingIntent.getBroadcast(context, placeId.hashCode(), intent, flags)
    }

    internal companion object {
        const val EXTRA_PLACE_ID: String = "place_id"
        private const val SCHEME: String = "nightjar-place"
        private const val PREFS: String = "place_proximity"
        private const val KEY_IDS: String = "ids"
        private const val NO_EXPIRY: Long = -1L
    }
}

private const val NO_LOCATION_PERMISSION: String = "The location permission is not granted."

private const val PLACE_LOCATION_TAG: String = "PlaceLocation"

private fun requireLocationPermission(context: Context) {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
    ) {
        NjLog.w(PLACE_LOCATION_TAG, "The place alerts are not started: the location permission is not granted.")
        throw SecurityException(NO_LOCATION_PERMISSION)
    }
}
