package dev.nightjar.mast.app.wiring.radioactions

import android.content.ContentResolver
import android.provider.Settings
import dev.nightjar.mast.app.wiring.bridge.OldValueNotSaved
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.actions.radio_kill_switch.AirplaneModePort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SystemCommand
import nightjar.contract.v1.SystemCommandResult
import java.util.concurrent.atomic.AtomicLong

/**
 * Airplane mode through the bridge system command, so the bridge records the previous state before
 * the change and switch-off and Restore everything can put it back.
 *
 * - Read: the global setting `airplane_mode_on`, which every app can read. No root is needed.
 * - Change: `SystemCommand.AirplaneMode` with a new change number. The bridge runs the fixed
 *   connectivity command. No caller text reaches a shell.
 * - Change without the bridge: when the bridge is not connected, the same airplane toggle runs
 *   through the root shell as one of two fixed scripts. The bridge path always comes first.
 *
 * @param requests The bridge request channel, read at each call so a new connection is used.
 * @param shell The root shell of the fallback.
 * @param resolver Reads the global setting.
 * @param io Runs the setting read and the root shell fallback.
 */
class BridgeAirplaneModePort(
    private val requests: () -> BridgeRequests,
    private val shell: BridgeLauncher.RootShell,
    private val resolver: ContentResolver,
    private val io: CoroutineDispatcher,
    private val timeoutMs: Long = TIMEOUT_MS,
) : AirplaneModePort {
    private val nextTxn = AtomicLong(System.currentTimeMillis())

    override suspend fun isOn(): Boolean? = withContext(io) {
        try {
            when (Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, OFF)) {
                OFF -> false
                ON -> true
                else -> null
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The airplane mode cannot be read (${e::class.java.simpleName}).")
            null
        }
    }

    override suspend fun set(on: Boolean): ControlResult {
        val command = SystemCommand(
            txn_id = nextTxn.incrementAndGet(),
            airplane_mode = SystemCommand.AirplaneMode(on = on),
        )
        val reply = try {
            requests().sendSystemCommand(command, timeoutMs)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The airplane mode command failed (${e::class.java.simpleName}).")
            return ControlResult.Failed("the bridge call failed")
        }
        if (reply is BridgeReply.NotSent) return setThroughShell(on)
        if (reply is BridgeReply.Answered) OldValueNotSaved.log(TAG, reply.value.old_value_not_saved)
        return resultOf(reply)
    }

    private suspend fun setThroughShell(on: Boolean): ControlResult = withContext(io) {
        val result = try {
            shell.run(if (on) ENABLE_SCRIPT else DISABLE_SCRIPT, SHELL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The airplane mode root command failed (${e::class.java.simpleName}).")
            return@withContext ControlResult.Failed("the root shell failed")
        }
        when (result.exitCode) {
            0 -> ControlResult.Done(null)
            SHELL_NOT_STARTED -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the bridge is not connected and there is no root shell")
            else -> ControlResult.Failed("the airplane mode root command ended with ${result.exitCode}")
        }
    }

    companion object {
        private const val TAG = "NjAirplaneMode"
        private const val OFF = 0
        private const val ON = 1
        private const val SHELL_NOT_STARTED = -1
        private const val SHELL_TIMEOUT_MS = 15_000L

        /** Turns airplane mode on without the bridge. Fixed text. */
        const val ENABLE_SCRIPT: String = "/system/bin/cmd connectivity airplane-mode enable\n"

        /** Turns airplane mode off without the bridge. Fixed text. */
        const val DISABLE_SCRIPT: String = "/system/bin/cmd connectivity airplane-mode disable\n"

        /** The longest wait for the bridge answer. */
        const val TIMEOUT_MS: Long = 20_000L

        /** Maps the bridge answer to the control result. */
        fun resultOf(reply: BridgeReply<SystemCommandResult>): ControlResult = when (reply) {
            is BridgeReply.NotSent -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "the bridge is not connected")
            is BridgeReply.Unknown -> ControlResult.Failed("the bridge did not answer")
            is BridgeReply.Answered -> when (reply.value.status) {
                ExtStatus.EXT_STATUS_OK -> ControlResult.Done(null, oldValueNotSaved = reply.value.old_value_not_saved)
                ExtStatus.EXT_STATUS_REFUSED, ExtStatus.EXT_STATUS_UNSUPPORTED ->
                    ControlResult.Refused(RefuseReason.NOT_AVAILABLE, reply.value.error_code.ifBlank { "refused" })
                else -> ControlResult.Failed("the airplane mode command failed: " + reply.value.error_code)
            }
        }
    }
}
