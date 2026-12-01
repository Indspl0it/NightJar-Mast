package dev.nightjar.mast.ui.onboarding.check.module

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** The result of one boot module install. */
sealed interface ModuleInstallResult {
    /**
     * The installer put the module in place.
     *
     * @property restartNeeded True when the module starts only after the next phone restart.
     */
    data class Installed(val restartNeeded: Boolean) : ModuleInstallResult

    /**
     * The install did not complete. [reason] is the installer's own reason text, shown as given.
     * The installer leaves the phone as it was.
     */
    data class Failed(val reason: String) : ModuleInstallResult
}

/**
 * The boot module installer. The frozen API has no installer interface for screens, so this
 * package declares this local one. The app binds it to its root installer. When no binding is
 * present (a build without the installer), this screen installs nothing and runs no root command.
 */
fun interface BootModuleInstaller {
    /** Installs the boot module. It returns when the installer has finished or failed. */
    suspend fun install(): ModuleInstallResult
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class BootModuleInstallerModule {
    @BindsOptionalOf
    abstract fun installer(): BootModuleInstaller
}
