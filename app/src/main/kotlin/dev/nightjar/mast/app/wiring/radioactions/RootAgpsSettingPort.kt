package dev.nightjar.mast.app.wiring.radioactions

import android.content.ContentResolver
import android.provider.Settings
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The A-GPS switch through the root shell. Read: the global setting `assisted_gps_enabled`, which
 * every app can read (default on). Change: one of two fixed `settings put` scripts, because the
 * write needs a system permission. No caller text reaches the shell.
 */
class RootAgpsSettingPort(
    private val shell: BridgeLauncher.RootShell,
    private val resolver: ContentResolver,
    private val io: CoroutineDispatcher,
) : AgpsSettingPort {

    override suspend fun isEnabled(): Boolean? = withContext(io) {
        try {
            when (Settings.Global.getInt(resolver, SETTING, ON)) {
                OFF -> false
                ON -> true
                else -> null
            }
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The A-GPS setting cannot be read (${e::class.java.simpleName}).")
            null
        }
    }

    override suspend fun set(enabled: Boolean): ControlResult = withContext(io) {
        val result = try {
            shell.run(if (enabled) ENABLE_SCRIPT else DISABLE_SCRIPT, TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The A-GPS command failed (${e::class.java.simpleName}).")
            return@withContext ControlResult.Failed("the root shell failed")
        }
        when (result.exitCode) {
            0 -> ControlResult.Done(null)
            SHELL_NOT_STARTED -> ControlResult.Refused(RefuseReason.NOT_AVAILABLE, "no root shell")
            else -> ControlResult.Failed("the A-GPS command ended with ${result.exitCode}")
        }
    }

    companion object {
        private const val TAG = "NjAgpsSetting"
        private const val OFF = 0
        private const val ON = 1
        private const val SHELL_NOT_STARTED = -1
        private const val TIMEOUT_MS = 15_000L

        /** The AOSP global setting of the A-GPS switch. */
        const val SETTING: String = "assisted_gps_enabled"

        /** Turns A-GPS on. Fixed text. */
        const val ENABLE_SCRIPT: String = "settings put global assisted_gps_enabled 1\n"

        /** Turns A-GPS off. Fixed text. */
        const val DISABLE_SCRIPT: String = "settings put global assisted_gps_enabled 0\n"
    }
}
