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

/** The answer of the downloader to a map position. */
enum class MapTilesPlan {
    /** A download is queued for the region of the position. */
    QUEUED,

    /** The complete file of the region is on the phone. */
    COVERED,

    /** The position cannot be used: no position, or an accuracy above 2 km. Nothing was queued. */
    IGNORED,

    /** No map region host is set, so nothing was queued. */
    HOST_NOT_SET,

    /** No region outline holds the position or lies within 25 km of it. Nothing was queued. */
    NO_REGION,

    /** The region file of this build failed its hash check. The user can download it again in Settings. */
    FAILED_CHECK,
}

/**
 * The map tiles that the map screen needs, planned from the screen's own location input.
 *
 * The map screen shows the position that it gets from the phone, a mock position too. The port
 * plans the map region for it. It plans map data only: no tower, place, geofence or detector reads
 * this input. The position stays on the phone: the region is found offline from the signed list of
 * regions. Each call is one try for one event. A call that fails is not tried again; the next event
 * asks again.
 */
interface MapTilesPort {
    /** True while a map download runs. */
    val downloading: Flow<Boolean>

    /**
     * True while the map source cannot give data: the list of regions did not pass its checks, or
     * a request was blocked, so the download stopped. It changes with the next download run, which
     * an event starts (a new place, an app start). Not every port knows it.
     */
    val sourceUnavailable: Flow<Boolean> get() = flowOf(false)

    /**
     * True while the region of the map position has a file that failed its hash check and the phone
     * has not downloaded it again. It ends when the user downloads it again or a new build replaces it.
     */
    val fileFailed: Flow<Boolean> get() = flowOf(false)

    /** Plans the region file of the region that holds the position, when the phone has no complete file of it. */
    suspend fun planAroundFix(latitude: Double, longitude: Double, accuracyMetres: Double?): MapTilesPlan
}

/** Why the area under the map has no tiles. The screen shows one line for the reason. */
enum class EmptyAreaReason {
    /** A map download runs. The tiles arrive soon. */
    DOWNLOAD_RUNNING,

    /** The phone has no connection. The map downloads when the connection returns. */
    NO_CONNECTION,

    /** The tiles are not downloaded yet. */
    NOT_DOWNLOADED,

    /** No map region host is set, so nothing can download. */
    SERVER_NOT_SET,

    /** The list of regions did not pass its checks. The download stopped. */
    SOURCE_UNAVAILABLE,

    /** No region of the list holds this position. */
    NO_REGION,

    /** The region file of this position failed its hash check. Settings has "Download again". */
    FILE_FAILED_CHECK,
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
        noRegion: Boolean = false,
        fileFailed: Boolean = false,
    ): EmptyAreaReason = when {
        serverNotSet -> EmptyAreaReason.SERVER_NOT_SET
        sourceUnavailable -> EmptyAreaReason.SOURCE_UNAVAILABLE
        fileFailed -> EmptyAreaReason.FILE_FAILED_CHECK
        noRegion && !downloading -> EmptyAreaReason.NO_REGION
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

/** Plans the map region for the map screen and tells why the area under the map is empty. */
@HiltViewModel
class MapTilesViewModel internal constructor(
    private val port: MapTilesPort?,
    network: NetworkStatus,
) : ViewModel() {

    @Inject
    constructor(port: Optional<MapTilesPort>, network: NetworkStatus) : this(port.orElse(null), network)

    private val lastPlan = MutableStateFlow<MapTilesPlan?>(null)
    private var lastPlace: Pair<Int, Int>? = null

    val uiState: StateFlow<MapTilesUiState> = combine(
        port?.downloading ?: flowOf(false),
        network.online,
        lastPlan,
        port?.sourceUnavailable ?: flowOf(false),
        port?.fileFailed ?: flowOf(false),
    ) { downloading, online, plan, noSource, failed ->
        MapTilesUiState(
            EmptyAreaRules.reason(
                downloading = downloading,
                online = online,
                serverNotSet = plan == MapTilesPlan.HOST_NOT_SET,
                sourceUnavailable = noSource,
                noRegion = plan == MapTilesPlan.NO_REGION,
                fileFailed = failed,
            ),
        )
    }
        .catch { e ->
            if (e is CancellationException) throw e
            emit(MapTilesUiState())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), MapTilesUiState())

    /**
     * The map shows [latitude], [longitude] now. It asks for the region of it once for each new
     * 1/16 degree cell. The same cell asks nothing: a failed ask waits for the next new place.
     */
    fun onPosition(latitude: Double, longitude: Double, accuracyMetres: Double?) {
        val target = port ?: return
        val key = EmptyAreaRules.placeKey(latitude, longitude)
        if (key == lastPlace) return
        lastPlace = key
        ask { target.planAroundFix(latitude, longitude, accuracyMetres) }
    }

    private fun ask(plan: suspend () -> MapTilesPlan) {
        viewModelScope.launch {
            try {
                lastPlan.value = plan()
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
