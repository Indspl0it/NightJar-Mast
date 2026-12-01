package dev.nightjar.mast.recorder.location

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.CancellationSignal
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * The only location providers that the recorder asks for. They give satellite fixes or passive fixes.
 * The network and fused providers are not in this list on purpose: they can send cell and Wi-Fi
 * data to a third party. No other value can reach [SatelliteLocationSource.fixes].
 *
 * @property androidName the provider name that [LocationManager] uses.
 */
enum class FixProvider(val androidName: String) {
    GPS(LocationManager.GPS_PROVIDER),
    PASSIVE(LocationManager.PASSIVE_PROVIDER),
}

/**
 * One location fix, as the platform gave it.
 *
 * @property provider the provider that made the fix. A passive fix keeps the name of the provider
 *   that made it, for example `gps`.
 * @property accM the horizontal accuracy in metres, or null when not known.
 * @property speedMps the ground speed in metres per second, or null when not known.
 * @property wallMs the fix time, UTC epoch milliseconds.
 * @property elapsedNs the fix time on the elapsed clock.
 * @property mock true when an app made the fix up (a mock location).
 */
data class RawFix(
    val provider: String,
    val lat: Double,
    val lon: Double,
    val accM: Double?,
    val speedMps: Double?,
    val wallMs: Long,
    val elapsedNs: Long,
    val mock: Boolean = false,
)

/** Location fixes from the satellite and passive providers only. */
interface SatelliteLocationSource {
    /**
     * The fixes of [provider] at about [intervalMs]. The request starts on collection and stops when
     * the collection ends.
     *
     * @throws SecurityException when the location permission is missing.
     */
    fun fixes(provider: FixProvider, intervalMs: Long): Flow<RawFix>

    /**
     * One fresh satellite fix, or null when none came within [timeoutMs]. The receiver turns on for
     * this one request and off again. It never returns the last known location.
     *
     * @throws SecurityException when the location permission is missing.
     */
    suspend fun currentFix(timeoutMs: Long): RawFix?
}

/** Tells if the app holds the precise location permission. */
fun interface LocationPermission {
    fun granted(): Boolean

    /**
     * Emits at each change of the permission, so a reader does not need to ask again and again.
     * Cold. The default never emits.
     */
    fun changes(): Flow<Unit> = emptyFlow()
}

/** [LocationPermission] from the platform permission state. */
class AndroidLocationPermission(private val context: Context) : LocationPermission {
    override fun granted(): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** The system tells the app at each change of the precise location operation (the permission or its mode). */
    override fun changes(): Flow<Unit> = callbackFlow {
        val ops = context.getSystemService(AppOpsManager::class.java)
        if (ops == null) {
            close()
            return@callbackFlow
        }
        val listener = AppOpsManager.OnOpChangedListener { _, _ -> trySend(Unit) }
        ops.startWatchingMode(AppOpsManager.OPSTR_FINE_LOCATION, context.packageName, listener)
        awaitClose { ops.stopWatchingMode(listener) }
    }.conflate()
}

/**
 * [SatelliteLocationSource] on [LocationManager]. It never reads the last known location, so a
 * fix is never older than the request.
 */
class AndroidSatelliteLocationSource(
    private val context: Context,
    private val executor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nj-location").apply { isDaemon = true }
    },
) : SatelliteLocationSource {

    private val manager: LocationManager? = context.getSystemService(LocationManager::class.java)

    override fun fixes(provider: FixProvider, intervalMs: Long): Flow<RawFix> = callbackFlow {
        val manager = manager
        if (manager == null || provider.androidName !in manager.allProviders) {
            // No such provider on this phone: no fixes, and no error.
            awaitClose { }
            return@callbackFlow
        }
        val listener = LocationListener { location -> toRawFix(location)?.let { trySend(it) } }
        val request = LocationRequest.Builder(intervalMs.coerceAtLeast(0L))
            .setMinUpdateIntervalMillis(intervalMs.coerceAtLeast(0L))
            .setMinUpdateDistanceMeters(
                if (provider == FixProvider.PASSIVE) LocationSampler.PASSIVE_MIN_DISTANCE_M else 0f,
            )
            .build()
        // A SecurityException goes to the collector: the permission is missing.
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("The location permission is not granted.")
        }
        manager.requestLocationUpdates(provider.androidName, request, executor, listener)
        awaitClose { manager.removeUpdates(listener) }
    }

    override suspend fun currentFix(timeoutMs: Long): RawFix? {
        val manager = manager ?: return null
        if (FixProvider.GPS.androidName !in manager.allProviders) return null
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("The location permission is not granted.")
        }
        val signal = CancellationSignal()
        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { signal.cancel() }
                    manager.getCurrentLocation(FixProvider.GPS.androidName, signal, executor) { location ->
                        if (continuation.isActive) continuation.resume(location?.let(::toRawFix))
                    }
                }
            }
        } finally {
            signal.cancel()
        }
    }

    private fun toRawFix(location: Location): RawFix? {
        val provider = location.provider ?: return null
        return RawFix(
            provider = provider,
            lat = location.latitude,
            lon = location.longitude,
            accM = if (location.hasAccuracy()) location.accuracy.toDouble() else null,
            speedMps = if (location.hasSpeed()) location.speed.toDouble() else null,
            wallMs = location.time,
            elapsedNs = location.elapsedRealtimeNanos,
            mock = location.isMock,
        )
    }
}
