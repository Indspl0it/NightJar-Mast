package dev.nightjar.mast.app.wiring.module

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.module.BundledModuleAssets
import dev.nightjar.mast.bridge.module.ModuleBridge
import dev.nightjar.mast.bridge.module.ModuleFiles
import dev.nightjar.mast.bridge.module.RootModuleFiles
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.bridge.module.ShellRootProviderProbe
import dev.nightjar.mast.ui.health.state.bootgap.BootInstallOutcome
import dev.nightjar.mast.ui.health.state.bootgap.BootModuleInstallPort
import dev.nightjar.mast.ui.onboarding.check.module.BootModuleInstaller
import dev.nightjar.mast.ui.onboarding.check.module.ModuleInstallResult
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.inject.Provider
import javax.inject.Singleton
import dev.nightjar.mast.alerts.R as AlertsR

/**
 * Binds the boot module installer of the onboarding check.
 *
 * - The module bridge sends the install and remove as bridge system commands
 *   ([SystemCommandModuleBridge]). The app
 *   checks the staged zip hash as root first. The root manager is found with one fixed read-only
 *   root script.
 * - The module zip and its sha256 sidecar are app assets, made by the app build from the boot
 *   module packaging.
 * - After a good install the app offers a phone restart. The restart runs at once.
 */
@Module
@InstallIn(SingletonComponent::class)
object ModuleInstallWiringModule {

    @Provides
    @Singleton
    fun moduleBridge(requests: Provider<BridgeRequests>): ModuleBridge =
        SystemCommandModuleBridge({ requests.get() }, ShellRootProviderProbe(BridgeLauncher.SuShell()))

    @Provides
    @Singleton
    fun moduleFiles(): ModuleFiles = RootModuleFiles(BridgeLauncher.SuShell())

    @Provides
    @Singleton
    fun phoneReboot(): RootPhoneReboot = RootPhoneReboot(BridgeLauncher.SuShell(), Dispatchers.IO)

    @Provides
    @Singleton
    fun bootModuleInstaller(
        @ApplicationContext context: Context,
        files: ModuleFiles,
        bridge: ModuleBridge,
        sink: Provider<NoticeSink>,
    ): BootModuleInstaller = AppBootModuleInstaller(
        load = { BundledModuleAssets.load { path -> openAsset(context, path) } },
        files = files,
        bridge = bridge,
        workDir = { File(context.cacheDir, WORK_DIR) },
        describe = { kind, detail -> describe(context, kind, detail) },
        offerReboot = { ModuleRebootNotifier(context, sink.get(), AlertsR.drawable.nj_alert_small_icon).offer() },
        io = Dispatchers.IO,
    )

    /**
     * The install port of the Health row. It runs the same installer as the device check, so the
     * two buttons never run two installs: the installer serialises them.
     */
    @Provides
    @Singleton
    fun healthBootModuleInstall(installer: BootModuleInstaller): BootModuleInstallPort = BootModuleInstallPort {
        when (val result = installer.install()) {
            is ModuleInstallResult.Installed -> BootInstallOutcome.Installed(result.restartNeeded)
            is ModuleInstallResult.Failed -> BootInstallOutcome.Failed(result.reason)
        }
    }

    /** The reason text of a failed install. */
    internal fun describe(context: Context, kind: ModuleInstallFailure, detail: String?): String = when (kind) {
        ModuleInstallFailure.PACKAGE -> context.getString(R.string.module_install_failed_package)
        ModuleInstallFailure.ROOT -> context.getString(R.string.module_install_failed_root)
        ModuleInstallFailure.NO_MANAGER -> context.getString(R.string.module_install_failed_no_manager)
        ModuleInstallFailure.PROVIDER -> context.getString(ModuleInstallReasons.providerReason(detail))
        ModuleInstallFailure.UNEXPECTED -> context.getString(R.string.module_install_failed_unexpected)
    }

    /** Opens an asset, or null when this build does not have it. */
    private fun openAsset(context: Context, path: String): InputStream? = try {
        context.assets.open(path)
    } catch (_: IOException) {
        null
    }

    private const val WORK_DIR = "module_install"
}
