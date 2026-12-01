package dev.nightjar.mast.research.probe

import android.net.Uri
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.research.nv.ResearchAuditLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Optional
import javax.inject.Inject

/** The wizard pages, in order. */
enum class WizardPage { INTRO, RUN, CAPABILITIES, DRAFT, SAVE }

/** One progress row. */
data class StepRow(val step: ProbeStep, val status: StepStatus = StepStatus.WAITING)

/** The result of a save. */
enum class SaveState { IDLE, SAVED, FAILED }

/**
 * The state of the probe wizard.
 *
 * @property linterAvailable False when no profile linter is bound; only the built-in checks run.
 */
data class ProbeWizardUiState(
    val available: Boolean = false,
    val page: WizardPage = WizardPage.INTRO,
    val rows: List<StepRow> = ProbeStep.entries.map { StepRow(it) },
    val running: Boolean = false,
    val capabilities: List<ProbeCapability> = emptyList(),
    val yaml: String = "",
    val builtInIssues: List<BuiltInIssue> = emptyList(),
    val lintIssues: List<LintIssue> = emptyList(),
    val linterAvailable: Boolean = false,
    val save: SaveState = SaveState.IDLE,
) {
    val finished: Boolean get() = !running && rows.none { it.status == StepStatus.WAITING || it.status == StepStatus.RUNNING }
    val canGoNext: Boolean get() = when (page) {
        WizardPage.INTRO -> available
        WizardPage.RUN -> finished
        WizardPage.CAPABILITIES, WizardPage.DRAFT -> true
        WizardPage.SAVE -> false
    }
}

/**
 * The capability probe wizard. It sends only the read-only [ProbeCommand]s, one per step, with a
 * timeout, and builds a draft profile on the phone. It never writes to the modem and uploads
 * nothing.
 */
@HiltViewModel
class ProbeWizardViewModel internal constructor(
    private val bridge: Optional<ProbeBridge>,
    private val linter: Optional<ProfileLinter>,
    private val audit: Optional<ResearchAuditLog>,
    private val writer: ProfileDocumentWriter,
    private val device: DeviceFacts,
    private val io: CoroutineDispatcher,
) : ViewModel() {
    @Inject
    constructor(
        bridge: Optional<ProbeBridge>,
        linter: Optional<ProfileLinter>,
        audit: Optional<ResearchAuditLog>,
        writer: ProfileDocumentWriter,
        @IoDispatcher io: CoroutineDispatcher,
    ) : this(
        bridge,
        linter,
        audit,
        writer,
        DeviceFacts(Build.MANUFACTURER.orEmpty(), Build.MODEL.orEmpty(), Build.VERSION.SDK_INT),
        io,
    )

    private val state = MutableStateFlow(ProbeWizardUiState(available = bridge.isPresent, linterAvailable = linter.isPresent))
    private var runJob: Job? = null

    val uiState: StateFlow<ProbeWizardUiState> = state.asStateFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    /** Goes to the next page. Leaving the intro starts the run. */
    fun next() {
        val current = state.value
        if (!current.canGoNext) return
        val page = WizardPage.entries.getOrNull(current.page.ordinal + 1) ?: return
        state.update { it.copy(page = page, save = SaveState.IDLE) }
        if (page == WizardPage.RUN) start()
    }

    /** Goes to the previous page. Returns false on the first page, so the caller leaves the tool. */
    fun previous(): Boolean {
        val current = state.value
        if (current.page == WizardPage.INTRO) return false
        if (current.page == WizardPage.RUN) cancel()
        val page = WizardPage.entries[current.page.ordinal - 1]
        state.update { it.copy(page = page, save = SaveState.IDLE) }
        return true
    }

    /** Runs the probe again from the first step. */
    fun rerun() {
        if (state.value.page != WizardPage.RUN) return
        start()
    }

    fun cancel() {
        runJob?.cancel()
        runJob = null
        state.update { s ->
            s.copy(
                running = false,
                rows = s.rows.map { if (it.status == StepStatus.RUNNING || it.status == StepStatus.WAITING) it.copy(status = StepStatus.FAILED) else it },
            )
        }
    }

    /** Writes the draft to the document the user created. */
    fun save(uri: Uri) {
        val yaml = state.value.yaml
        if (yaml.isEmpty()) return
        viewModelScope.launch {
            val ok = withContext(io) { writer.save(uri, yaml) }
            state.update { it.copy(save = if (ok) SaveState.SAVED else SaveState.FAILED) }
        }
    }

    private fun start() {
        if (!bridge.isPresent) return
        runJob?.cancel()
        state.update {
            it.copy(running = true, rows = ProbeStep.entries.map { s -> StepRow(s) }, capabilities = emptyList(), yaml = "")
        }
        runJob = viewModelScope.launch {
            val facts = LinkedHashMap<ProbeStep, Map<String, String>>()
            val capabilities = LinkedHashMap<String, ProbeCapability>()
            for (step in ProbeStep.entries) {
                setStatus(step, StepStatus.RUNNING)
                val answer = query(ProbeCommand.of(step))
                val status = when {
                    answer == null -> StepStatus.FAILED
                    answer.found -> StepStatus.FOUND
                    else -> StepStatus.NOT_FOUND
                }
                if (answer != null) {
                    facts[step] = answer.facts
                    // A later step may confirm a capability that an earlier step could not see.
                    answer.capabilities.forEach { cap ->
                        val old = capabilities[cap.id]
                        if (old == null || (!old.available && cap.available)) capabilities[cap.id] = cap
                    }
                }
                setStatus(step, status)
            }
            finish(facts, capabilities.values.sortedWith(compareBy({ it.tier }, { it.id })))
        }
    }

    private suspend fun query(command: ProbeCommand): ProbeAnswer? = try {
        withTimeout(STEP_TIMEOUT_MS) { bridge.get().query(command) }
    } catch (_: TimeoutCancellationException) {
        null
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private suspend fun finish(facts: Map<ProbeStep, Map<String, String>>, capabilities: List<ProbeCapability>) {
        val yaml = ProfileDraft.yaml(device, facts, capabilities)
        val builtIn = ProfileDraft.builtInIssues(yaml, device, capabilities)
        val lint = if (linter.isPresent) {
            runCatching { linter.get().lint(yaml) }.getOrElse { listOf(LintIssue(error = true, message = it.javaClass.simpleName)) }
        } else {
            emptyList()
        }
        record()
        state.update {
            it.copy(running = false, capabilities = capabilities, yaml = yaml, builtInIssues = builtIn, lintIssues = lint)
        }
    }

    private suspend fun record() {
        if (!audit.isPresent) return
        try {
            audit.get().record(TOOL, TARGET, isWrite = false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // The audit store failed. The probe only read; the result still shows.
        }
    }

    private fun setStatus(step: ProbeStep, status: StepStatus) = state.update { s ->
        s.copy(rows = s.rows.map { if (it.step == step) it.copy(status = status) else it })
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        const val STEP_TIMEOUT_MS: Long = 10_000
        const val TOOL: String = "probe"
        const val TARGET: String = "capability_probe"
    }
}
