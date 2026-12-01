package dev.nightjar.mast.app.wiring.module

import dev.nightjar.mast.bridge.module.BundledModuleAssets
import dev.nightjar.mast.bridge.module.InstallResult
import dev.nightjar.mast.bridge.module.ModuleBridge
import dev.nightjar.mast.bridge.module.ModuleFiles
import dev.nightjar.mast.bridge.module.ModuleInstaller
import dev.nightjar.mast.bridge.module.ModuleState
import dev.nightjar.mast.bridge.module.ShellModuleBridge
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.ui.onboarding.check.module.BootModuleInstaller
import dev.nightjar.mast.ui.onboarding.check.module.ModuleInstallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Why a boot module install did not complete, for the reason text that the screen shows. */
enum class ModuleInstallFailure {
    /** The module zip in the app is missing or damaged, or does not match its hash. */
    PACKAGE,

    /** Root access did not work: the zip could not be staged or the root shell did not answer. */
    ROOT,

    /** No supported root manager (Magisk, KernelSU or APatch) was found. */
    NO_MANAGER,

    /** The root manager refused or failed. The detail is a bridge code or its own message. It is not shown as it is. */
    PROVIDER,

    /** An unexpected fault. */
    UNEXPECTED,
}

/**
 * The boot module installer of the onboarding check, over the module installer of the bridge.
 *
 * - The module zip and its hash come from the app assets ([BundledModuleAssets]). A missing or
 *   damaged zip installs nothing.
 * - The install runs the verified path of [ModuleInstaller]: local hash check, root staging with a
 *   second check, then the root manager install command through [ModuleBridge].
 * - After a good install the module starts at the next phone restart, so the result says that a
 *   restart is needed and [offerReboot] offers it. An install that was already done but waits for
 *   a restart offers it too. An offer that fails never fails the install.
 * - Every failure is a reason text from [describe] and one log line with the kind and the code.
 *   Only cancellation is thrown.
 *
 * One install runs at a time, on [io].
 *
 * @param load reads the bundled module from the assets.
 * @param workDir gives the private folder for the local zip copy. It is read on [io].
 * @param describe gives the reason text of a failure, with the root manager detail when one exists.
 */
class AppBootModuleInstaller(
    private val load: () -> BundledModuleAssets.Loaded,
    private val files: ModuleFiles,
    private val bridge: ModuleBridge,
    private val workDir: () -> File,
    private val describe: (ModuleInstallFailure, String?) -> String,
    private val offerReboot: () -> Unit,
    private val io: CoroutineDispatcher,
) : BootModuleInstaller {
    private val mutex = Mutex()

    override suspend fun install(): ModuleInstallResult = mutex.withLock {
        withContext(io) {
            try {
                run()
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                failed(ModuleInstallFailure.UNEXPECTED)
            }
        }
    }

    private fun run(): ModuleInstallResult {
        val module = (load() as? BundledModuleAssets.Loaded.Ready)?.module ?: return failed(ModuleInstallFailure.PACKAGE)
        val installer = ModuleInstaller(module, files, bridge, workDir())
        return when (val result = installer.install()) {
            is InstallResult.RestartToFinish -> installedNeedingRestart()
            InstallResult.AlreadyCurrent ->
                if (installer.state() is ModuleState.RestartToFinish) installedNeedingRestart() else ModuleInstallResult.Installed(restartNeeded = false)
            InstallResult.PackagedHashMismatch -> failed(ModuleInstallFailure.PACKAGE)
            is InstallResult.StagingFailed, InstallResult.BridgeUnavailable -> failed(ModuleInstallFailure.ROOT)
            is InstallResult.Refused ->
                if (result.code == ShellModuleBridge.CODE_NO_MANAGER) {
                    failed(ModuleInstallFailure.NO_MANAGER)
                } else {
                    failed(ModuleInstallFailure.PROVIDER, result.code)
                }
            is InstallResult.ProviderFailed -> failed(ModuleInstallFailure.PROVIDER, result.output.ifBlank { null })
        }
    }

    private fun installedNeedingRestart(): ModuleInstallResult {
        try {
            offerReboot()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            // The module is installed. The screen still says that a restart is needed.
        }
        return ModuleInstallResult.Installed(restartNeeded = true)
    }

    /** Logs the kind and the code (never free text of the root manager), then gives the reason text. */
    private fun failed(kind: ModuleInstallFailure, detail: String? = null): ModuleInstallResult {
        NjLog.w(TAG, "Boot module install did not complete: kind=${kind.name}, detail=${ModuleInstallReasons.loggable(detail)}.")
        return ModuleInstallResult.Failed(describe(kind, detail))
    }

    private companion object {
        private const val TAG = "ModuleInstall"
    }
}
