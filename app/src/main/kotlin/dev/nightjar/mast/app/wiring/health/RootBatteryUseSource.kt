package dev.nightjar.mast.app.wiring.health

import android.os.Process
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.health.vm.BatteryUseSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * The battery use of the app for the Health screen, from a root dump ([RootBatteryUse]).
 *
 * The dump is slow and each run can show a superuser notice, so only the Health screen calls it,
 * once per opening, on [io]. A failed read gives null (not known), never a made-up value.
 *
 * @param io the dispatcher of the blocking shell run.
 * @param read the read itself; the default runs the root dump for this app.
 */
class RootBatteryUseSource(
    private val io: CoroutineDispatcher,
    private val read: () -> Double? = { RootBatteryUse(BridgeLauncher.SuShell(), Process.myUid()).percentPerDay() },
) : BatteryUseSource {
    override suspend fun percentPerDay(): Double? = try {
        withContext(io) { read() }?.takeIf { it.isFinite() && it >= 0.0 }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // RootBatteryUse logs its own failures; anything else is logged here and reads as not known.
        NjLog.w(TAG, "The battery use is not read (${e.javaClass.simpleName}).")
        null
    }

    private companion object {
        const val TAG: String = "NightJarHealth"
    }
}
