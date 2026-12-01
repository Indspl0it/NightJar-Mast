package dev.nightjar.mast.policy.triggers.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * The Wi-Fi connection from a [ConnectivityManager] network callback.
 *
 * The callback asks for the location fields of the Wi-Fi info. Without the location permission,
 * or with location off, the system hides the BSSID and SSID; the link then has null values and
 * the monitor reads the network as unknown, which counts as not familiar.
 *
 * When the phone has more than one Wi-Fi network (for example during a hand-over), the network
 * that changed last is the current one. When the callback cannot start, the link is
 * [WifiLink.Unknown].
 */
class AndroidWifiLinkSource(private val context: Context) : WifiLinkSource {

    override fun links(): Flow<WifiLink> = callbackFlow {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            trySend(WifiLink.Unknown)
            awaitClose()
            return@callbackFlow
        }
        val lock = Any()
        // Guarded by lock. The Wi-Fi networks in the order of their last change; bounded below.
        val networks = LinkedHashMap<Network, WifiLink.Connected>()

        fun publish() {
            val current = synchronized(lock) { networks.values.lastOrNull() }
            trySend(current ?: WifiLink.Disconnected)
        }

        val callback = object : NetworkCallback(NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val info = capabilities.transportInfo as? WifiInfo
                val link = WifiLink.Connected(
                    bssid = WifiLink.normalizeBssid(info?.bssid),
                    ssid = WifiLink.normalizeSsid(info?.ssid),
                )
                synchronized(lock) {
                    networks.remove(network)
                    networks[network] = link
                    while (networks.size > MAX_NETWORKS) networks.remove(networks.keys.first())
                }
                publish()
            }

            override fun onLost(network: Network) {
                synchronized(lock) { networks.remove(network) }
                publish()
            }

            override fun onUnavailable() {
                trySend(WifiLink.Unknown)
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val registered = try {
            manager.registerNetworkCallback(request, callback)
            true
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The Wi-Fi network callback could not start.", e)
            false
        }
        if (!registered) {
            trySend(WifiLink.Unknown)
            awaitClose()
            return@callbackFlow
        }
        // No callback comes when no Wi-Fi network exists. So at start the networks that exist now
        // are read once: with no Wi-Fi network among them the first state is "disconnected" at
        // once. With a Wi-Fi network, its callback comes and gives the state. There is no timer.
        if (!hasWifiNetwork(manager)) publish()
        awaitClose {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                NjLog.w(TAG, "The Wi-Fi network callback could not stop.", e)
            }
        }
    }.distinctUntilChanged()

    /** True when a Wi-Fi network exists now. A read that fails counts as true: the callback then answers. */
    @Suppress("DEPRECATION")
    private fun hasWifiNetwork(manager: ConnectivityManager): Boolean = try {
        manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        NjLog.w(TAG, "The Wi-Fi networks could not be read at start.", e)
        true
    }

    private companion object {
        const val TAG: String = "WifiLinkSource"
        const val MAX_NETWORKS: Int = 8
    }
}
