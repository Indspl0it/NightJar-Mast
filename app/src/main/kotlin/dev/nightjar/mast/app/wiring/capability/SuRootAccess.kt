package dev.nightjar.mast.app.wiring.capability

import dev.nightjar.mast.backend.bridgeclient.health.RootAccess
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible

/**
 * The root check of the bridge launcher: runs the fixed script `id -u` through `su` and expects
 * `0`. No caller text reaches the shell.
 *
 * - exit code 0 and output `0`: [RootCheck.GRANTED]
 * - exit code -1 (the shell did not start, or it did not end in time): [RootCheck.UNKNOWN]
 * - any other result, for example a root manager that refused: [RootCheck.DENIED]
 *
 * The check blocks while the root manager asks the user, so it runs on [ioDispatcher] and a
 * cancellation interrupts the wait.
 */
class SuRootAccess(
    private val shell: BridgeLauncher.RootShell,
    private val ioDispatcher: CoroutineDispatcher,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) : RootAccess {
    init {
        require(timeoutMs > 0) { "The root check timeout must be positive: $timeoutMs" }
    }

    override suspend fun check(): RootCheck = try {
        val result = runInterruptible(ioDispatcher) { shell.run(SCRIPT_ID, timeoutMs) }
        classify(result)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        RootCheck.UNKNOWN
    }

    companion object {
        /** The only script: print the user ID of the root shell. */
        const val SCRIPT_ID: String = "id -u\n"

        /** Below the 30 s limit of the bridge health monitor, so the monitor sees the real result. */
        const val DEFAULT_TIMEOUT_MS: Long = 25_000L

        /** The root check result of [result]. */
        fun classify(result: BridgeLauncher.ShellResult): RootCheck = when {
            result.exitCode == SHELL_NOT_STARTED -> RootCheck.UNKNOWN
            result.exitCode == 0 && result.stdout.trim() == ROOT_UID -> RootCheck.GRANTED
            else -> RootCheck.DENIED
        }

        private const val SHELL_NOT_STARTED = -1
        private const val ROOT_UID = "0"
    }
}
