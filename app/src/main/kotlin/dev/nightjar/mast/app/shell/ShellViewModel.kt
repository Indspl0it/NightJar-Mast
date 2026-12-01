package dev.nightjar.mast.app.shell

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.read.HealthFeed
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import java.util.Optional
import javax.inject.Inject

/**
 * The view model of the shell. Its sources come in as lazy handles, so creating it builds no
 * reader and opens no database. [ShellModel] gets each source on the I/O dispatcher when the shell
 * first collects its state.
 */
@HiltViewModel
internal class ShellViewModel @Inject constructor(
    incidents: Optional<Lazy<IncidentReader>>,
    health: Optional<Lazy<HealthFeed>>,
    firstRun: FirstRunStore,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val model = ShellModel(
        incidents = { incidents.orElse(null)?.get() },
        health = { health.orElse(null)?.get() },
        firstRunDone = firstRun.complete,
        scope = viewModelScope,
        sourceDispatcher = ioDispatcher,
    )

    /** The shell state: the unread badge, the monitoring state and whether the first run is finished. */
    val uiState: StateFlow<ShellUiState> = model.uiState
}
