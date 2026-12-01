package dev.nightjar.mast.policy.triggers.wifi

import kotlinx.coroutines.flow.Flow

/**
 * The Wi-Fi connection of the phone, as the network callback reports it.
 *
 * The raw BSSID and SSID stay in memory only. The familiarity monitor hashes them at once and
 * never stores, logs or sends them.
 */
sealed interface WifiLink {
    /** The phone has no Wi-Fi connection: Wi-Fi is off or not connected. */
    data object Disconnected : WifiLink

    /**
     * The phone has a Wi-Fi connection.
     *
     * @property bssid The access point BSSID in lower case, or null when the system hides it (no
     *   location permission or location off).
     * @property ssid The network SSID without quotes, or null when the system hides it.
     */
    data class Connected(val bssid: String?, val ssid: String?) : WifiLink {
        override fun toString(): String = "Connected(bssid=${if (bssid == null) "hidden" else "set"}, " +
            "ssid=${if (ssid == null) "hidden" else "set"})"
    }

    /** NightJar cannot tell if the phone has a Wi-Fi connection, for example the callback failed. */
    data object Unknown : WifiLink

    companion object {
        /** The BSSID that the system gives when it hides the real one. */
        const val HIDDEN_BSSID: String = "02:00:00:00:00:00"

        /** The SSID that the system gives when it hides the real one. */
        const val HIDDEN_SSID: String = "<unknown ssid>"

        private const val MAX_SSID_LENGTH: Int = 64

        /** [raw] as a BSSID in lower case, or null when it is missing, hidden or not a valid BSSID. */
        fun normalizeBssid(raw: String?): String? {
            val value = raw?.trim()?.lowercase() ?: return null
            if (value == HIDDEN_BSSID || !BSSID.matches(value) || value == "00:00:00:00:00:00") return null
            return value
        }

        /** [raw] as an SSID without the surrounding quotes, or null when it is missing or hidden. */
        fun normalizeSsid(raw: String?): String? {
            val value = raw ?: return null
            if (value == HIDDEN_SSID) return null
            val unquoted = if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                value.substring(1, value.length - 1)
            } else {
                value
            }
            if (unquoted.isEmpty() || unquoted == HIDDEN_SSID || unquoted.length > MAX_SSID_LENGTH) return null
            return unquoted
        }

        private val BSSID = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
    }
}

/** The source of the Wi-Fi connection. */
fun interface WifiLinkSource {
    /** The connection now, then each change. */
    fun links(): Flow<WifiLink>
}
