package dev.nightjar.mast.app.wiring.roottoggle

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Reads, over the root shell, the SSID of the current Wi-Fi network (`cmd wifi status`) and the
 * SSIDs of the user's saved Wi-Fi networks (`cmd wifi list-networks`). The trusted list is the
 * saved list: the phone is on trusted Wi-Fi when the current SSID is one of them.
 *
 * @param shell the root shell of the bridge launcher.
 * @param io runs the blocking shell call.
 */
class RootSavedWifi(
    private val shell: BridgeLauncher.RootShell,
    private val io: CoroutineDispatcher,
) {
    /** True when the current Wi-Fi SSID is a saved network; false otherwise or when it cannot be read. */
    suspend fun onTrustedWifi(): Boolean {
        val out = withContext(io) {
            try {
                shell.run(SCRIPT, TIMEOUT_MS).takeIf { it.exitCode == 0 }?.stdout
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                null
            }
        } ?: return false
        val current = currentSsid(out) ?: return false
        return current in savedSsids(out)
    }

    companion object {
        private const val TIMEOUT_MS: Long = 10_000L
        private const val LIST_MARK: String = "NJ_LIST"

        internal const val SCRIPT: String = "cmd wifi status\necho $LIST_MARK\ncmd wifi list-networks\n"

        private val CONNECTED = Regex("connected to \"(.*)\"")

        /** The SSID of the current network from the status part, or null when not connected. */
        internal fun currentSsid(out: String): String? {
            val status = out.substringBefore(LIST_MARK)
            return status.lineSequence().firstNotNullOfOrNull { line ->
                CONNECTED.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
            }
        }

        /**
         * The saved SSIDs from the list part. Each row is `<network id> <SSID> <security type>`;
         * the SSID is what lies between the ID and the last word, so it may hold spaces.
         */
        internal fun savedSsids(out: String): Set<String> {
            val list = out.substringAfter(LIST_MARK, missingDelimiterValue = "")
            return list.lineSequence().mapNotNull { line ->
                val row = line.trim()
                val id = row.substringBefore(' ')
                if (id.isEmpty() || !id.all(Char::isDigit)) return@mapNotNull null
                val rest = row.substringAfter(' ').trim()
                val ssid = rest.substringBeforeLast(' ', missingDelimiterValue = "").trim().removeSurrounding("\"")
                ssid.takeIf { it.isNotEmpty() }
            }.toSet()
        }
    }
}
