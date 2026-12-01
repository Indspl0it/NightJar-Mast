package dev.nightjar.mast.research.write

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.research.unlock.WriteReadiness
import java.util.Optional
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The write step of Research.
 *
 * @property available false when this build has no write path. The step then says "Not available yet".
 * @property submitting true while a write runs. A second write waits until it ends.
 * @property lastTarget the target of the last write, or null before the first write.
 * @property lastOutcome the result of the last write: the refusal, the read-back, or the automatic
 *   revert after a mismatch. There is no override for a refusal.
 * @property auditMissing true when an audit row of the last write could not be stored.
 * @property recent the newest research writes in the journal, newest first.
 */
data class ResearchWriteUiState(
    val available: Boolean = false,
    val submitting: Boolean = false,
    val lastTarget: String? = null,
    val lastOutcome: ResearchWriteOutcome? = null,
    val auditMissing: Boolean = false,
    val recent: List<ResearchWriteRecord> = emptyList(),
)

/** Sends research writes and shows the result. */
@HiltViewModel
class ResearchWriteViewModel internal constructor(
    private val flow: ResearchWriteFlow,
    available: Boolean,
) : ViewModel() {

    @Inject
    constructor(
        readiness: WriteReadiness,
        submitter: Optional<ResearchWriteSubmitter>,
        audit: Optional<ResearchWriteAudit>,
        clock: Optional<Clock>,
    ) : this(
        ResearchWriteFlow(
            gate = readiness,
            submitter = submitter.orElse(null),
            audit = audit.orElse(null),
            wallMs = if (clock.isPresent) clock.get()::wallMs else System::currentTimeMillis,
        ),
        available = submitter.isPresent,
    )

    private val state = MutableStateFlow(ResearchWriteUiState(available = available))

    val uiState: StateFlow<ResearchWriteUiState> =
        state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    init {
        refresh()
    }

    /** Reads the recent research writes again, for example after the start-up resolution. */
    fun refresh() {
        viewModelScope.launch {
            val recent = flow.recent()
            state.update { it.copy(recent = recent) }
        }
    }

    /**
     * Sends [request]. Does nothing while another write runs. The write flow checks the gate again
     * before it sends.
     */
    fun submit(request: ResearchWriteRequest) {
        var started = false
        state.update {
            if (it.submitting) {
                it
            } else {
                started = true
                it.copy(submitting = true, lastTarget = request.target, lastOutcome = null, auditMissing = false)
            }
        }
        if (!started) return
        viewModelScope.launch {
            try {
                val result = flow.submit(request)
                logFailure(request.target, result.outcome)
                state.update { it.copy(lastOutcome = result.outcome, auditMissing = !result.audited) }
            } finally {
                state.update { it.copy(submitting = false) }
            }
            val recent = flow.recent()
            state.update { it.copy(recent = recent) }
        }
    }

    /** Closes the result of the last write. */
    fun dismissResult() {
        state.update { if (it.submitting) it else it.copy(lastTarget = null, lastOutcome = null, auditMissing = false) }
    }

    /** One log line for a research write that did not apply, with the cause and no values. */
    private fun logFailure(target: String, outcome: ResearchWriteOutcome) {
        val cause = when (outcome) {
            is ResearchWriteOutcome.Refused -> "refused (${outcome.reason}) ${outcome.detail}"
            is ResearchWriteOutcome.Failed -> "failed: ${outcome.error}"
            ResearchWriteOutcome.NotAvailable -> "not available"
            is ResearchWriteOutcome.Pending -> "pending: ${outcome.detail}"
            is ResearchWriteOutcome.Applied -> return
        }
        NjLog.w(TAG, "Research write to $target: $cause.")
    }

    private companion object {
        const val TAG = "NightJarResearch"
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
