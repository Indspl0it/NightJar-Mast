package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.backend.bridgeclient.ipc.BRIDGE_SOCKET_NAME
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.BridgeProbe
import dev.nightjar.mast.bridge.launcher.BridgeStopper
import dev.nightjar.mast.dal.api.model.CommandOutcome
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * Asks whether a bridge runs, without ever opening a connection to it.
 *
 * The bridge runs one session at a time, and every connection from the app that passes the peer
 * check starts that session. A probe that connects therefore either takes the session slot for a
 * moment (the client's own connect at the same time is then refused as busy, and the session
 * drops), or meets the client's session and is refused. Both happened on the reference phone after
 * the watchdog asked for a start while the client was connected or reconnecting. So:
 *
 * - When the client has a session ([sessionUp]), the bridge runs. Nothing else is asked.
 * - Else [listening] checks that the bridge socket listens, without connecting
 *   ([RootSocketListenCheck]).
 *
 * Call it off the main thread: [listening] can block for the root shell.
 */
class SessionAwareBridgeProbe(
    private val sessionUp: () -> Boolean,
    private val listening: () -> Boolean,
) : BridgeProbe {
    override fun isAlive(): Boolean {
        val up = try {
            sessionUp()
        } catch (e: RuntimeException) {
            false
        }
        if (up) return true
        return try {
            listening()
        } catch (e: RuntimeException) {
            false
        }
    }
}

/**
 * Checks through the root shell whether a listening Unix socket with the abstract name
 * [socketName] exists, from the socket table of the kernel (`/proc/net/unix`). It reads the table
 * only: it never connects, so it never takes or disturbs the bridge session. An app cannot read
 * that table, so the check needs root; the launcher runs only with root.
 *
 * A listening socket has the "accepting connections" flag (`00010000`) and the unconnected state
 * (`01`); the sockets of accepted connections carry the same name but not that flag.
 *
 * @param socketName Letters, digits and underscores only, so it is safe inside the script.
 */
class RootSocketListenCheck(
    private val shell: BridgeLauncher.RootShell,
    private val socketName: String = BRIDGE_SOCKET_NAME,
) : () -> Boolean {
    init {
        require(SOCKET_NAME.matches(socketName)) { "Not a valid socket name" }
    }

    /** The root script. Exit status 0 means that the socket listens. */
    internal val script: String =
        "grep -qE '^[0-9A-Fa-f]+: [0-9A-Fa-f]+ [0-9A-Fa-f]+ 00010000 [0-9A-Fa-f]+ 01 [0-9]+ @$socketName\$' " +
            "/proc/net/unix\n"

    /** True only when the script ran and found the listening socket. Never throws. */
    override fun invoke(): Boolean = try {
        shell.run(script, TIMEOUT_MS).exitCode == 0
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        false
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        val SOCKET_NAME = Regex("[A-Za-z0-9_]+")
    }
}

/**
 * Asks a running bridge to stop through the IPC shutdown command, before the launcher installs a
 * new binary. It works only while the client has a session. Without one it returns false, and the
 * launcher waits for the old bridge as it does for any stop that was not sent.
 *
 * It blocks the calling thread (the launcher thread, never the main thread) until the command ends.
 */
class CommandBridgeStopper(private val shutdown: suspend () -> CommandOutcome) : BridgeStopper {
    override fun requestShutdown(): Boolean = try {
        runBlocking { shutdown() } is CommandOutcome.Success
    } catch (e: RuntimeException) {
        false
    }
}

/**
 * The sha256 of the packaged bridge binary for this phone, from the BuildConfig of the bridge
 * module. The build writes one constant per built ABI, for example `BRIDGE_SHA256_ARM64_V8A`, so
 * the constant is looked up by name for each ABI of the phone, best ABI first.
 *
 * An empty result means that this build has no bridge for the phone. The launcher then reports
 * "not built" and starts nothing.
 */
object BridgeBinarySha {
    private const val BUILD_CONFIG_CLASS = "dev.nightjar.mast.bridge.BuildConfig"
    private const val PREFIX = "BRIDGE_SHA256_"

    /** The constant name for [abi], for example `BRIDGE_SHA256_ARM64_V8A` for `arm64-v8a`. */
    fun constantName(abi: String): String = PREFIX + abi.uppercase(Locale.ROOT).replace('-', '_')

    /**
     * The first non-empty constant for [abis], in order, or an empty string. [lookup] gives the
     * value of one constant, or null when the build has none.
     */
    fun forAbis(abis: List<String>, lookup: (String) -> String?): String {
        for (abi in abis) {
            if (abi.isBlank()) continue
            val value = lookup(constantName(abi))?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return ""
    }

    /** The value of one constant of the bridge BuildConfig, or null when it does not exist. */
    fun buildConfigValue(name: String): String? = try {
        Class.forName(BUILD_CONFIG_CLASS).getField(name).get(null) as? String
    } catch (e: ReflectiveOperationException) {
        null
    } catch (e: LinkageError) {
        null
    } catch (e: SecurityException) {
        null
    }
}
