package dev.nightjar.mast.app.wiring.module

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.enforcement.mechanisms.module.BootModuleChannel
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleOverlayPort
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleShell
import dev.nightjar.mast.enforcement.mechanisms.module.ShellRun
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Provider
import javax.inject.Singleton

/**
 * The overlay requests to the boot module through the bridge ([BridgeModuleOverlayPort]), and the
 * request channel from the app to the boot module ([BootModuleChannel]), over the root shell
 * of the bridge launcher. Request numbers start at the wall clock time in milliseconds, so a new
 * process never reuses the number of an old report.
 */
@Module
@InstallIn(SingletonComponent::class)
object BootModuleChannelModule {
    /** The time limit of one request. A restore runs the bridge restore and the firewall flush. */
    private const val TIMEOUT_MS: Long = 240_000L

    @Provides
    @Singleton
    fun bootModuleChannel(): BootModuleChannel {
        val ids = AtomicLong(System.currentTimeMillis())
        return BootModuleChannel(shell = moduleShell(BridgeLauncher.SuShell()), nextId = { ids.incrementAndGet() })
    }

    /** The configuration overlays of the boot module, through the bridge. The SUPL action uses them. */
    @Provides
    @Singleton
    fun moduleOverlayPort(bridge: Provider<BridgeRequests>): ModuleOverlayPort =
        BridgeModuleOverlayPort({ bridge.get() })

    /** [ModuleShell] over [shell]. A shell that did not start (exit code -1) or threw gives null. */
    fun moduleShell(shell: BridgeLauncher.RootShell): ModuleShell = ModuleShell { script ->
        withContext(Dispatchers.IO) {
            try {
                shell.run(script, TIMEOUT_MS).takeIf { it.exitCode >= 0 }?.let { ShellRun(it.exitCode, it.stdout) }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                null
            }
        }
    }
}
