package dev.nightjar.mast.research.captures

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.replay.data.ReplaySession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** What the user asked for on a capture. */
enum class CaptureAction { SHARE, DELETE, OPEN }

/** An action on a capture that did not work. [name] is the capture name. */
data class CaptureFailure(val action: CaptureAction, val name: String)

/**
 * The state of the Captures screen.
 *
 * @property loading The list is being read.
 * @property available A capture library is in this build.
 * @property listFailed The list could not be read. [CapturesViewModel.refresh] reads it again.
 * @property busyId The capture that a Share or Delete is working on, or null.
 * @property shareLocation A prepared file for the share sheet. The screen opens the sheet, then calls
 *   [CapturesViewModel.shared].
 * @property openReplay The screen opens Replay, then calls [CapturesViewModel.openHandled].
 */
data class CapturesUiState(
    val loading: Boolean = true,
    val available: Boolean = false,
    val captures: List<SavedCapture> = emptyList(),
    val listFailed: Boolean = false,
    val busyId: String? = null,
    val failure: CaptureFailure? = null,
    val shareLocation: String? = null,
    val openReplay: Boolean = false,
    val export: DevExport = DevExport.Idle,
) {
    val totalBytes: Long get() = captures.sumOf { it.bytes.coerceAtLeast(0L) }
    val importedCount: Int get() = captures.count { it.kind == CaptureKind.IMPORTED }
}

/**
 * The Captures screen: the saved modem log slices with Open, Share and Delete, and the developer
 * export of the last 24 hours. Open sends the capture to Replay. A user's own tap applies at once.
 */
@HiltViewModel
class CapturesViewModel @Inject constructor(
    private val library: Optional<CaptureLibrary>,
    private val session: ReplaySession,
    private val exporter: Optional<Exporter>,
    private val clock: Optional<Clock>,
    private val mode: ResearchModeStore,
) : ViewModel() {
    private val state = MutableStateFlow(
        CapturesUiState(
            loading = library.isPresent,
            available = library.isPresent,
            export = if (exporter.isPresent) DevExport.Idle else DevExport.NotAvailable,
        ),
    )
    private var listJob: Job? = null

    val uiState: StateFlow<CapturesUiState> =
        state.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    init {
        load()
    }

    /** Reads the list again after a failed read. */
    fun refresh() {
        state.update { it.copy(loading = library.isPresent, listFailed = false) }
        load()
    }

    private fun load() {
        if (!library.isPresent) return
        listJob?.cancel()
        listJob = viewModelScope.launch {
            library.get().captures()
                .catch { error ->
                    if (error is CancellationException) throw error
                    state.update { it.copy(loading = false, listFailed = true) }
                }
                .collect { list ->
                    state.update { it.copy(loading = false, listFailed = false, captures = list.sortedByDescending { c -> c.savedAtMs }) }
                }
        }
    }

    /** Prepares capture [id] for the share sheet. */
    fun share(id: String) {
        val capture = begin(id) ?: return
        viewModelScope.launch {
            val location = try {
                library.get().shareLocation(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            state.update {
                if (location == null) {
                    it.copy(busyId = null, failure = CaptureFailure(CaptureAction.SHARE, capture.name))
                } else {
                    it.copy(busyId = null, shareLocation = location)
                }
            }
        }
    }

    /** Deletes capture [id] at once. */
    fun delete(id: String) {
        val capture = begin(id) ?: return
        viewModelScope.launch {
            val deleted = try {
                library.get().delete(id)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            state.update {
                it.copy(busyId = null, failure = if (deleted) null else CaptureFailure(CaptureAction.DELETE, capture.name))
            }
        }
    }

    /** Sends capture [id] to Replay as its file source. A capture that Replay cannot read gives a failure. */
    fun open(id: String) {
        val capture = state.value.captures.firstOrNull { it.id == id } ?: return
        val replay = capture.replay
        if (replay == null) {
            state.update { it.copy(failure = CaptureFailure(CaptureAction.OPEN, capture.name)) }
            return
        }
        session.requestOpen(replay)
        state.update { it.copy(openReplay = true, failure = null) }
    }

    private fun begin(id: String): SavedCapture? {
        var started: SavedCapture? = null
        state.update { current ->
            val capture = current.captures.firstOrNull { it.id == id }
            if (capture == null || current.busyId != null) {
                current
            } else {
                started = capture
                current.copy(busyId = id, failure = null)
            }
        }
        return started
    }

    /** Clears the share location after the share sheet opened. */
    fun shared() = state.update { it.copy(shareLocation = null) }

    /** Clears the open request after the screen opened Replay. */
    fun openHandled() = state.update { it.copy(openReplay = false) }

    fun dismissFailure() = state.update { it.copy(failure = null) }

    /** Runs the developer export of the last 24 hours. Does nothing while one runs or with research mode off. */
    fun startExport() {
        if (!exporter.isPresent || state.value.export == DevExport.Running) return
        state.update { it.copy(export = DevExport.Running) }
        viewModelScope.launch {
            val on = try {
                mode.enabled.first()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
            if (!on) {
                state.update { it.copy(export = DevExport.Idle) }
                return@launch
            }
            val now = if (clock.isPresent) clock.get().wallMs() else System.currentTimeMillis()
            val result = try {
                exporter.get().export(ExportRequest(fromMs = (now - DAY_MS).coerceAtLeast(0), toMs = now, redact = true))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ExportResult.Failed("export")
            }
            val next = when (result) {
                is ExportResult.Written -> DevExport.Ready(result.location)
                ExportResult.Empty -> DevExport.Empty
                is ExportResult.Refused, is ExportResult.Failed -> DevExport.Failed
            }
            state.update { it.copy(export = next) }
        }
    }

    /** Clears a finished export after the share sheet opened. */
    fun exportShared() = state.update { if (it.export is DevExport.Ready) it.copy(export = DevExport.Idle) else it }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        private const val DAY_MS: Long = 24L * 60 * 60 * 1000
    }
}
