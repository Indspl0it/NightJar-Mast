package dev.nightjar.mast.app.wiring.firewall

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bringup.appStarts
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.enforcement.mechanisms.module.BootModuleChannel
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.plus
import javax.inject.Provider

/**
 * Checks the telemetry firewall once at each app start. The one path is the module request: the
 * module shell wakes a running watch, or starts a new watch when none runs. The check is event
 * driven. It runs once for each start value of [starts] and has no timer, no retry and no second
 * try: a check that fails waits for the next app start. It never throws.
 *
 * @param starts One value for each app start.
 * @param check Asks the module shell for the check.
 */
class FirewallRecheck(
    private val starts: Flow<Unit>,
    private val check: suspend () -> ModuleReply,
) {
    /** Starts the checks in [scope]. */
    fun start(scope: CoroutineScope) {
        starts.onEach { runOnce() }.launchIn(scope)
    }

    /** One check. The answer goes to the log by kind only. */
    internal suspend fun runOnce() {
        val read = try {
            check()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The firewall check failed (${e::class.java.simpleName}).")
            return
        }
        NjLog.i(TAG, "Firewall check: ${read::class.java.simpleName}")
    }

    private companion object {
        const val TAG = "NjFirewallRecheck"
    }
}

/** Starts [FirewallRecheck] with the app. */
@Module
@InstallIn(SingletonComponent::class)
object FirewallRecheckModule {
    /** The name of the app-start task in logs. */
    const val TASK_NAME: String = "firewall_recheck"

    @Provides
    @IntoSet
    fun firewallRecheckTask(
        module: Provider<BootModuleChannel>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = TASK_NAME
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            FirewallRecheck(appStarts()) { module.get().firewallCheck() }.start(scope + Dispatchers.IO)
        }
    }
}
