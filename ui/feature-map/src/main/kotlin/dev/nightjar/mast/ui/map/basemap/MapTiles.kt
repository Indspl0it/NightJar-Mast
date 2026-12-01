package dev.nightjar.mast.ui.map.basemap

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.cos
import kotlin.math.floor
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The answer of the downloader to a map position or to the area the map shows. */
enum class MapTilesPlan {
    /** Tiles are queued for the area. */
    QUEUED,

    /** A stored or planned area already holds it. */
    COVERED,

    /** The position or the bounds cannot be used. Nothing was queued. */
    IGNORED,

    /** No map tile server is set, so nothing was queued. */
    HOST_NOT_SET,
}

/**
 * The map tiles that the map screen needs, planned from the screen's own location input.
 *
 * The map screen shows the position that it gets from the phone, a mock position too. The port
 * plans map tiles for it and for the area on screen. It plans tiles only: no tower, place, geofence
 * or detector reads this input. The position stays on the phone. Each call is one try for one
 * event. A call that fails is not tried again; the next event asks again.
 */
interface MapTilesPort {
    /** True while a map download runs. */
    val downloading: Flow<Boolean>

    /**
     * True while the tile source has no map for the area: the source answered "not found" for the
     * world tile, so the download stopped. It changes with the next download run, which an event
     * starts (a new place, an app start). Not every port knows it.
     */
    val sourceUnavailable: Flow<Boolean> get() = flowOf(false)

    /** Plans the 50 km circle around the position when no stored or planned area holds it. */
    suspend fun planAroundFix(latitude: Double, longitude: Double, accuracyMetres: Double?): MapTilesPlan

    /** Plans the tiles of the area on screen. [zoom] is the zoom of the tiles that the map draws. */
    suspend fun planVisibleArea(south: Double, west: Double, north: Double, east: Double, zoom: Int): MapTilesPlan
}

/** Why the area under the map has no tiles. The screen shows one line for the reason. */
enum class EmptyAreaReason {
    /** A map download runs. The tiles arrive soon. */
    DOWNLOAD_RUNNING,

    /** The phone has no connection. The map downloads when the connection returns. */
    NO_CONNECTION,

    /** The tiles are not downloaded yet. */
    NOT_DOWNLOADED,

    /** No map tile server is set, so nothing can download. */
    SERVER_NOT_SET,

    /** The tile source has no map for the area. The download stopped. */
    SOURCE_UNAVAILABLE,
}

/** The map tile state of the map screen. */
data class MapTilesUiState(val reason: EmptyAreaReason = EmptyAreaReason.NOT_DOWNLOADED)

/** The rule for [EmptyAreaReason]. Pure, for tests. */
object EmptyAreaRules {
    /**
     * A running download comes first: the tiles are on the way. Without one, a phone with no
     * connection says so. Otherwise the tiles are not downloaded yet.
     */
    fun reason(
        downloading: Boolean,
        online: Boolean,
        serverNotSet: Boolean,
        sourceUnavailable: Boolean = false,
    ): EmptyAreaReason = when {
        serverNotSet -> EmptyAreaReason.SERVER_NOT_SET
        sourceUnavailable -> EmptyAreaReason.SOURCE_UNAVAILABLE
        downloading -> EmptyAreaReason.DOWNLOAD_RUNNING
        !online -> EmptyAreaReason.NO_CONNECTION
        else -> EmptyAreaReason.NOT_DOWNLOADED
    }

    /** The 1/16 degree cell of a position: the unit that decides when a new circle is asked for. */
    fun placeKey(latitude: Double, longitude: Double): Pair<Int, Int> =
        floor(latitude * CELLS_PER_DEGREE).toInt() to floor(longitude * CELLS_PER_DEGREE).toInt()

    private const val CELLS_PER_DEGREE = 16
}

/** The geographic bounds of the area on screen. */
data class VisibleBounds(val south: Double, val west: Double, val north: Double, val east: Double)

/** The bounds of the map box. Pure, for tests. */
object VisibleBoundsRules {
    private const val METRES_PER_DEGREE = 111_320.0
    private const val MIN_COS = 0.01
    private const val MAX_LAT = 90.0
    private const val MAX_LON = 180.0

    /**
     * The bounds of a box of [widthDp] x [heightDp] with [metresPerDp] at its centre
     * ([latitude], [longitude]). The bounds stay inside the world.
     */
    fun of(latitude: Double, longitude: Double, metresPerDp: Double, widthDp: Float, heightDp: Float): VisibleBounds? {
        if (!(metresPerDp > 0.0) || !(widthDp > 0f) || !(heightDp > 0f)) return null
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        val dLat = heightDp / 2.0 * metresPerDp / METRES_PER_DEGREE
        val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(MIN_COS)
        val dLon = widthDp / 2.0 * metresPerDp / (METRES_PER_DEGREE * cosLat)
        return VisibleBounds(
            south = (latitude - dLat).coerceIn(-MAX_LAT, MAX_LAT),
            west = (longitude - dLon).coerceIn(-MAX_LON, MAX_LON),
            north = (latitude + dLat).coerceIn(-MAX_LAT, MAX_LAT),
            east = (longitude + dLon).coerceIn(-MAX_LON, MAX_LON),
        )
    }
}

/** Tells whether the phone has a connection. It is event-driven: it never polls. */
interface NetworkStatus {
    /** True while the default network can reach the internet. Emits again on each change. */
    val online: Flow<Boolean>
}

private const val NETWORK_TAG: String = "AndroidNetworkStatus"

/** The connectivity manager of Android, through its default network callback. */
class AndroidNetworkStatus @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : NetworkStatus {

    override val online: Flow<Boolean> = callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            // No manager: the state is not known, so the screen must not claim "no connection".
            trySend(true)
            NjLog.w(NETWORK_TAG, "The connection state is not known: the phone has no connectivity manager.")
            awaitClose { }
            return@callbackFlow
        }
        // The check sits in this block so that lint and a reader see it next to the calls.
        if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            NjLog.w(NETWORK_TAG, "The connection state is not known: the network state permission is not granted.")
            trySend(true)
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(true)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        try {
            val active = manager.activeNetwork
            val caps = active?.let { manager.getNetworkCapabilities(it) }
            trySend(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
            manager.registerDefaultNetworkCallback(callback)
        } catch (e: SecurityException) {
            NjLog.w(NETWORK_TAG, "The connection state is not known: the system refused the read.", e)
            trySend(true)
        }
        awaitClose {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (_: IllegalArgumentException) {
                // The callback was never registered.
            }
        }
    }.distinctUntilChanged()
}

/** Plans the map tiles for the map screen and tells why the area under the map is empty. */
@HiltViewModel
class MapTilesViewModel internal constructor(
    private val port: MapTilesPort?,
    network: NetworkStatus,
) : ViewModel() {

    @Inject
    constructor(port: Optional<MapTilesPort>, network: NetworkStatus) : this(port.orElse(null), network)

    private val serverNotSet = MutableStateFlow(false)
    private var lastPlace: Pair<Int, Int>? = null

    val uiState: StateFlow<MapTilesUiState> = combine(
        port?.downloading ?: flowOf(false),
        network.online,
        serverNotSet,
        port?.sourceUnavailable ?: flowOf(false),
    ) { downloading, online, notSet, noSource ->
        MapTilesUiState(EmptyAreaRules.reason(downloading, online, notSet, noSource))
    }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(MapTilesUiState())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MapTilesUiState())

    /**
     * The map shows [latitude], [longitude] now. It asks for the circle around it once for each new
     * 1/16 degree cell. The same cell asks nothing: a failed ask waits for the next new place.
     */
    fun onPosition(latitude: Double, longitude: Double, accuracyMetres: Double?) {
        val target = port ?: return
        val key = EmptyAreaRules.placeKey(latitude, longitude)
        if (key == lastPlace) return
        lastPlace = key
        ask { target.planAroundFix(latitude, longitude, accuracyMetres) }
    }

    /** The camera settled over [bounds] at tile [zoom]. One ask for each settle event. */
    fun onCameraSettled(bounds: VisibleBounds, zoom: Int) {
        val target = port ?: return
        ask { target.planVisibleArea(bounds.south, bounds.west, bounds.north, bounds.east, zoom) }
    }

    private fun ask(plan: suspend () -> MapTilesPlan) {
        viewModelScope.launch {
            try {
                serverNotSet.value = plan() == MapTilesPlan.HOST_NOT_SET
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // One try for one event: no retry. The next event asks again.
            }
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

/** Declares the optional map tiles port and binds the network status. */
@Module
@InstallIn(SingletonComponent::class)
abstract class MapTilesInputs {
    @BindsOptionalOf
    abstract fun mapTilesPort(): MapTilesPort

    @Binds
    abstract fun networkStatus(status: AndroidNetworkStatus): NetworkStatus
}
