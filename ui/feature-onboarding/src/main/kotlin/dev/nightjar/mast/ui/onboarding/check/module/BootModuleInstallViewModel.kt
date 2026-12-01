package dev.nightjar.mast.ui.onboarding.check.module

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** The state of the boot module Install action. */
sealed interface ModuleInstallUiState {
    /** The Install button can start the installer. */
    data object Ready : ModuleInstallUiState

    /** No installer is in this build. The button says so and does nothing else. */
    data object NotAvailable : ModuleInstallUiState

    data object Working : ModuleInstallUiState

    data class Installed(val restartNeeded: Boolean) : ModuleInstallUiState

    /** [reason] is the installer's reason text, or null when the installer gave none. */
    data class Failed(val reason: String?) : ModuleInstallUiState
}

/**
 * Hands the boot module install off to the installer and keeps its result. It never retries by
 * itself and never runs a root command of its own.
 */
@HiltViewModel
class BootModuleInstallViewModel internal constructor(private val installer: BootModuleInstaller?) : ViewModel() {
    @Inject
    internal constructor(installer: Optional<BootModuleInstaller>) : this(installer.orElse(null))

    private val state = MutableStateFlow(initial())

    /** The single UI state. */
    val uiState: StateFlow<ModuleInstallUiState> = state.asStateFlow()

    /** Starts the installer. Does nothing while it runs, after a success, or with no installer. */
    fun install() {
        val installer = installer ?: return
        var start = false
        state.update { current ->
            // update can run this block again after a lost race, so the flag is reset each time.
            start = current is ModuleInstallUiState.Ready || current is ModuleInstallUiState.Failed
            if (start) ModuleInstallUiState.Working else current
        }
        if (!start) return
        viewModelScope.launch {
            val result = try {
                installer.install()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ModuleInstallResult.Failed("")
            }
            state.value = when (result) {
                is ModuleInstallResult.Installed -> ModuleInstallUiState.Installed(result.restartNeeded)
                is ModuleInstallResult.Failed -> ModuleInstallUiState.Failed(result.reason.trim().ifEmpty { null })
            }
        }
    }

    /** Clears a failure, so that the button shows again. */
    fun dismiss() {
        state.update { if (it is ModuleInstallUiState.Failed) initial() else it }
    }

    private fun initial(): ModuleInstallUiState =
        if (installer == null) ModuleInstallUiState.NotAvailable else ModuleInstallUiState.Ready
}
