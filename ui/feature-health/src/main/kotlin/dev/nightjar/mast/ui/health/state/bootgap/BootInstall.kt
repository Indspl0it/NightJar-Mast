package dev.nightjar.mast.ui.health.state.bootgap

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** The result of one boot module install, as the Health row shows it. */
sealed interface BootInstallOutcome {
    /**
     * The installer put the module in place.
     *
     * @property restartNeeded True when the module starts only after the next phone restart.
     */
    data class Installed(val restartNeeded: Boolean) : BootInstallOutcome

    /** The install did not complete. [reason] is the installer's own text, shown as given. */
    data class Failed(val reason: String) : BootInstallOutcome
}

/**
 * The boot module installer, as the Health row needs it. The app binds it to the same installer
 * that the device check uses, so both buttons run one install. When the binding is absent, the
 * row says that the installer is missing and runs nothing.
 */
fun interface BootModuleInstallPort {
    /** Installs the boot module. It returns when the installer has finished or failed. */
    suspend fun install(): BootInstallOutcome
}

/** Where the Health row is in an install. */
sealed interface BootInstallPhase {
    /** No install has started in this session. */
    data object Idle : BootInstallPhase

    /** The install runs. */
    data object Running : BootInstallPhase

    /** The install finished. */
    data class Installed(val restartNeeded: Boolean) : BootInstallPhase

    /** The install did not complete. */
    data class Failed(val reason: String) : BootInstallPhase
}

/**
 * What the boot module row shows about the install.
 *
 * @property available False when the app has no installer, so the row cannot install.
 */
data class BootInstallUi(
    val available: Boolean = false,
    val phase: BootInstallPhase = BootInstallPhase.Idle,
)

/** Declares the optional installer port. */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class BootInstallPortModule {
    @BindsOptionalOf
    abstract fun installPort(): BootModuleInstallPort
}
