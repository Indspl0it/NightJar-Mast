package dev.nightjar.mast.research.unlock

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.research.home.ResearchModeStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The state of the write conditions.
 *
 * @property loading the conditions are being read.
 * @property checks the result of each condition, in [UnlockCheck] order.
 */
data class WriteReadinessUiState(
    val loading: Boolean = true,
    val checks: List<CheckResult> = emptyList(),
) {
    /** True when every condition holds: the write button can work. */
    val canWrite: Boolean get() = !loading && UnlockRules.canWrite(checks)
}

/**
 * The write conditions for a Research tool that writes. It reads them again when research mode
 * changes and when the screen asks ([refresh]).
 */
@HiltViewModel
class WriteReadinessViewModel @Inject constructor(
    private val readiness: WriteReadiness,
    private val researchMode: ResearchModeStore,
) : ViewModel() {
    private val state = MutableStateFlow(WriteReadinessUiState())

    val uiState: StateFlow<WriteReadinessUiState> =
        state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    init {
        viewModelScope.launch {
            // Research mode going on or off changes the first condition at once.
            researchMode.enabled.collect { refresh() }
        }
    }

    /** Reads every condition again. */
    fun refresh() {
        viewModelScope.launch {
            val checks = readiness.evaluate()
            state.update { it.copy(loading = false, checks = checks) }
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}
