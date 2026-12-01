package dev.nightjar.mast.quality.tests.failure.radio

import android.os.SystemClock
import dev.nightjar.mast.quality.tests.security.DeviceShell

/**
 * Shell reads and the one root action of the radio failure tests.
 *
 * The reads (process ids, allowed network types) run as the shell UID and change nothing. The
 * only root action is [killBridge]: a fixed `kill -9` of a checked process id. It needs a lab
 * device where the shell UID has root. UiAutomation splits a command on spaces and runs no shell,
 * so the root script uses `${IFS}` between its words, and the root shell splits it again.
 */
internal object RadioShell {
    const val BRIDGE_PROCESS: String = "nightjar-bridge"
    const val PHONE_PROCESS: String = "com.android.phone"
    private const val POLL_MS = 100L

    /** Process ids of [name]. Empty when none runs. Tokens that are not numbers are ignored. */
    fun pids(name: String): Set<Int> {
        require(name.none(Char::isWhitespace)) { "No spaces allowed" }
        return DeviceShell.run("pidof $name").split(Regex("""\s+""")).mapNotNull { it.toIntOrNull() }
            .filter { it > 0 }.toSet()
    }

    /** The one bridge process id. Fails when none or more than one runs. */
    fun bridgePid(): Int {
        val pids = pids(BRIDGE_PROCESS)
        check(pids.size == 1) { "Expected one bridge process, found ${pids.size}." }
        return pids.single()
    }

    /** Kills the bridge process [pid] with SIGKILL, as root. */
    fun killBridge(pid: Int) {
        require(pid > 1) { "Not a valid process id: $pid" }
        check(pid in pids(BRIDGE_PROCESS)) { "Process $pid is not the bridge. Nothing was killed." }
        val script = "kill\${IFS}-9\${IFS}$pid"
        DeviceShell.run("su -c $script")
    }

    /** Waits up to [timeoutMs] for a bridge process other than [oldPid]. Returns it, or null. */
    fun awaitNewBridge(oldPid: Int, timeoutMs: Long): Int? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            pids(BRIDGE_PROCESS).firstOrNull { it != oldPid }?.let { return it }
            SystemClock.sleep(POLL_MS)
        }
        return null
    }

    /**
     * The allowed network types of the device, as read-only text: the telephony command answer
     * and the preferred network mode setting. The tests compare two readings as whole texts.
     */
    fun networkTypes(): String {
        val allowed = DeviceShell.run("cmd phone get-allowed-network-types-for-users").trim()
        val preferred = DeviceShell.run("settings get global preferred_network_mode").trim()
        return "allowed=$allowed; preferred=$preferred"
    }

    /** Polls [condition] every 100 ms for up to [timeoutMs]. Returns the elapsed time, or null. */
    fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Long? {
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < timeoutMs) {
            if (runCatching(condition).getOrDefault(false)) return SystemClock.elapsedRealtime() - start
            SystemClock.sleep(POLL_MS)
        }
        return null
    }
}
