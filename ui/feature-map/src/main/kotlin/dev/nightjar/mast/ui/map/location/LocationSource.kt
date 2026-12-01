package dev.nightjar.mast.ui.map.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.compose.runtime.Immutable
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import javax.inject.Inject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One position fix of this phone.
 *
 * @property latitude degrees.
 * @property longitude degrees.
 * @property accuracyMetres the horizontal accuracy, or null when not known.
 * @property bearingDegrees the heading, or null when not known.
 * @property timeMillis when the fix was taken, in UTC epoch milliseconds.
 */
@Immutable
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    val accuracyMetres: Double?,
    val bearingDegrees: Double?,
    val timeMillis: Long,
)

/**
 * The position of this phone, from the GPS and the passive provider only. Network location is
 * never asked for, so no position goes to a location service. The position stays on the phone.
 */
interface LocationSource {
    /** True when the user granted precise or approximate location. */
    fun hasPermission(): Boolean

    /** The last fix the phone holds, or null. */
    fun lastFix(): LocationFix?

    /**
     * New fixes while collected. Empty when permission is missing. This is the only satellite
     * request of the app that runs for a screen: it starts when the map is shown and stops when the
     * map is hidden.
     */
    fun fixes(): Flow<LocationFix>

    /**
     * True while the satellite receiver is on and searches without a fix, from the system
     * satellite status callback. False when it stops or when it has a fix. It needs no timer.
     * Empty when permission is missing or the phone has no such callback.
     */
    fun searching(): Flow<Boolean> = emptyFlow()
}

/** The Android location manager, GPS and passive providers only. */
class AndroidLocationSource @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : LocationSource {
    private val manager: LocationManager? = context.getSystemService(LocationManager::class.java)

    override fun hasPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    override fun lastFix(): LocationFix? {
        val lm = manager ?: return null
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            NjLog.w(TAG, "No last fix: the location permission is not granted.")
            return null
        }
        return try {
            PROVIDERS.mapNotNull { lastKnownOf(lm, it) }.maxByOrNull { it.time }?.toFix()
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    override fun fixes(): Flow<LocationFix> {
        val lm = manager ?: return emptyFlow()
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            NjLog.w(TAG, "No fixes: the location permission is not granted.")
            return emptyFlow()
        }
        return callbackFlow {
            val listener = LocationListener { location -> trySend(location.toFix()) }
            var refused = false
            for (provider in PROVIDERS) {
                if (lm.allProviders.contains(provider) && !requestUpdatesOf(lm, provider, listener)) {
                    refused = true
                    break
                }
            }
            if (refused) close()
            awaitClose { lm.removeUpdates(listener) }
        }
    }

    override fun searching(): Flow<Boolean> {
        val lm = manager ?: return emptyFlow()
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            NjLog.w(TAG, "No satellite status: the location permission is not granted.")
            return emptyFlow()
        }
        return callbackFlow {
            val callback = object : GnssStatus.Callback() {
                override fun onStarted() {
                    trySend(true)
                }

                override fun onFirstFix(ttffMillis: Int) {
                    trySend(false)
                }

                override fun onStopped() {
                    trySend(false)
                }
            }
            val registered = registerStatusOf(lm, callback)
            if (!registered) close()
            awaitClose { if (registered) lm.unregisterGnssStatusCallback(callback) }
        }.distinctUntilChanged()
    }

    // The three platform calls sit in their own methods, and each one checks its permission itself:
    // the lint check of a missing permission looks for the check in the method of the call.
    private fun lastKnownOf(lm: LocationManager, provider: String): Location? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return try {
            lm.getLastKnownLocation(provider)
        } catch (e: SecurityException) {
            NjLog.w(TAG, "No last fix: the system refused the location read.", e)
            null
        }
    }

    /** False when the system refused the updates. */
    private fun requestUpdatesOf(lm: LocationManager, provider: String, listener: LocationListener): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            lm.requestLocationUpdates(provider, UPDATE_MS, 0f, listener, Looper.getMainLooper())
            true
        } catch (e: SecurityException) {
            NjLog.w(TAG, "No fixes: the system refused the location updates.", e)
            false
        }
    }

    private fun registerStatusOf(lm: LocationManager, callback: GnssStatus.Callback): Boolean {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return try {
            lm.registerGnssStatusCallback(context.mainExecutor, callback)
        } catch (e: SecurityException) {
            NjLog.w(TAG, "No satellite status: the system refused the callback.", e)
            false
        }
    }

    private fun Location.toFix(): LocationFix = LocationFix(
        latitude = latitude,
        longitude = longitude,
        accuracyMetres = if (hasAccuracy()) accuracy.toDouble() else null,
        bearingDegrees = if (hasBearing()) bearing.toDouble() else null,
        timeMillis = time,
    )

    private companion object {
        const val TAG: String = "AndroidLocationSource"
        val PROVIDERS = listOf(LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        const val UPDATE_MS = 1_000L
    }
}

/** Binds the location source. */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocationModule {
    @Binds
    abstract fun locationSource(source: AndroidLocationSource): LocationSource
}

/** The great-circle distance between two points, in metres. */
fun distanceMetres(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dp = p2 - p1
    val dl = Math.toRadians(lon2 - lon1)
    val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
    return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
}

private const val EARTH_RADIUS_M = 6_371_008.8
