package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** The result of one phone restart request. */
enum class RebootOutcome {
    /** The restart command ran. The process normally ends before this result is read. */
    STARTED,

    /** A restart request runs already. */
    ALREADY_RUNNING,

    /** The root shell did not run the command, or the command failed. */
    FAILED,
}

/**
 * Restarts the phone through the root shell, for the boot module to start after an install.
 *
 * The request runs at once. It does not wait for a call. The command is fixed text:
 * `svc power reboot`, and the `reboot` tool when `svc` fails. No caller text reaches the shell.
 *
 * @param shell the root shell of the bridge launcher.
 * @param io runs the blocking shell call.
 */
class RootPhoneReboot(
    private val shell: BridgeLauncher.RootShell,
    private val io: CoroutineDispatcher,
) {
    private val running = Mutex()

    /** Restarts the phone. */
    suspend fun reboot(): RebootOutcome {
        if (!running.tryLock()) return RebootOutcome.ALREADY_RUNNING
        try {
            val result = withContext(NonCancellable + io) {
                try {
                    shell.run(SCRIPT, TIMEOUT_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    null
                }
            }
            return if (result?.exitCode == 0) RebootOutcome.STARTED else RebootOutcome.FAILED
        } finally {
            running.unlock()
        }
    }

    companion object {
        /** The fixed restart command. */
        const val SCRIPT: String = "svc power reboot 2>&1 || /system/bin/reboot 2>&1"

        internal const val TIMEOUT_MS: Long = 30_000L
    }
}
