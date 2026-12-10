package dev.nightjar.mast.research.replay.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureImport
import dev.nightjar.mast.research.replay.data.CaptureImporter
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySession
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.RunState
import kotlinx.coroutines.CoroutineDispatcher
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Optional
import javax.inject.Inject

/** The source tab. */
enum class SourceKind { RECORDER, FILE }

/** A quick recorder range. */
enum class QuickRange(val durationMs: Long) {
    HOUR(60L * 60 * 1000),
    DAY(24L * 60 * 60 * 1000),
    WEEK(7L * 24 * 60 * 60 * 1000),

    /** Everything the recorder holds: from time 0 to now. */
    ALL(Long.MAX_VALUE),
}

/** Where a file import is. */
sealed interface ImportState {
    data object Idle : ImportState

    data object Importing : ImportState

    data class Failed(val result: CaptureImport) : ImportState
}

/** The choices of the replay form. */
data class ReplayForm(
    val kind: SourceKind = SourceKind.RECORDER,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    val quick: QuickRange? = QuickRange.ALL,
    val sims: Set<Int> = emptySet(),
    val captureId: String? = null,
    val selected: List<String> = emptyList(),
    val import: ImportState = ImportState.Idle,
    val compareA: Int = 0,
    val compareB: Int = 1,
)

/**
 * The state of the replay screen.
 *
 * @property canRun True when the form makes a valid request and no run is running.
 */
data class ReplayUiState(
    val loading: Boolean = true,
    val runnerAvailable: Boolean = false,
    val catalogAvailable: Boolean = false,
    val canDecodeFiles: Boolean = false,
    val versions: List<AnalyzerVersion> = emptyList(),
    val captures: List<ImportedCapture> = emptyList(),
    val form: ReplayForm = ReplayForm(),
    val run: RunState = RunState.Idle,
    val canRun: Boolean = false,
)

/** The replay screen. The run lives in [ReplaySession]; this view model only starts and shows it. */
@HiltViewModel
class ReplayViewModel @Inject constructor(
    private val session: ReplaySession,
    private val importer: CaptureImporter,
    private val clock: Optional<Clock>,
    @IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    private val form = MutableStateFlow(ReplayForm())
    private val versions = MutableStateFlow<List<AnalyzerVersion>?>(null)

    init {
        // Open on the Captures screen sends one capture here: the form starts on that file.
        session.takeOpenRequest()?.let { id -> form.value = form.value.copy(kind = SourceKind.FILE, captureId = id) }
    }

    val uiState: StateFlow<ReplayUiState> = combine(
        form,
        versions,
        session.run,
        session.captures,
        session.canDecodeFiles.onStart { emit(false) },
    ) { f, v, run, captures, decode ->
        ReplayUiState(
            loading = v == null,
            runnerAvailable = session.runnerAvailable,
            catalogAvailable = session.catalogAvailable,
            canDecodeFiles = decode,
            versions = v.orEmpty(),
            captures = captures,
            form = f,
            run = run,
            canRun = run !is RunState.Running && request(f, v.orEmpty(), captures, decode) != null,
        )
    }.onStart { if (versions.value == null) versions.value = session.versions() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ReplayUiState())

    fun setKind(kind: SourceKind) = form.update { it.copy(kind = kind) }

    fun setQuickRange(range: QuickRange) = form.update { it.copy(quick = range, fromMs = null, toMs = null) }

    /** Sets a custom range from the date picker. A bad range is ignored. */
    fun setRange(fromMs: Long, toMs: Long) {
        if (fromMs < 0 || toMs < fromMs) return
        form.update { it.copy(quick = null, fromMs = fromMs, toMs = toMs) }
    }

    fun toggleSim(sim: Int) = form.update { it.copy(sims = if (sim in it.sims) it.sims - sim else it.sims + sim) }

    fun selectCapture(id: String) = form.update { it.copy(captureId = id) }

    /** Selects or clears an analyzer version. At most four are selected. */
    fun toggleVersion(key: String) = form.update { current ->
        when {
            key in current.selected -> current.copy(selected = current.selected - key, compareA = 0, compareB = 1)
            current.selected.size >= ReplayRequest.MAX_VERSIONS -> current
            else -> current.copy(selected = current.selected + key)
        }
    }

    /** Selects the two results that the diff compares, by index in the result list. */
    fun setCompare(a: Int, b: Int) {
        if (a == b || a < 0 || b < 0) return
        form.update { it.copy(compareA = a, compareB = b) }
    }

    /** Imports a file from the Storage Access Framework. */
    fun importFile(uri: Uri) {
        if (form.value.import == ImportState.Importing) return
        form.update { it.copy(import = ImportState.Importing) }
        viewModelScope.launch {
            val result = withContext(io) { runCatching { importer.import(uri) }.getOrDefault(CaptureImport.ReadFailed) }
            if (result is CaptureImport.Imported) {
                session.addCapture(result.capture)
                form.update { it.copy(import = ImportState.Idle, captureId = result.capture.id, kind = SourceKind.FILE) }
            } else {
                form.update { it.copy(import = ImportState.Failed(result)) }
            }
        }
    }

    /** Starts the run. Does nothing when the form is not complete. */
    fun run() {
        val state = uiState.value
        val request = request(state.form, state.versions, state.captures, state.canDecodeFiles) ?: return
        session.start(request)
    }

    fun cancel() = session.cancel()

    fun clearResult() = session.clear()

    private fun request(
        f: ReplayForm,
        all: List<AnalyzerVersion>,
        captures: List<ImportedCapture>,
        decode: Boolean,
    ): ReplayRequest? {
        val chosen = f.selected.mapNotNull { key -> all.firstOrNull { it.key == key } }
        if (chosen.isEmpty() || chosen.size > ReplayRequest.MAX_VERSIONS) return null
        val source = when (f.kind) {
            SourceKind.RECORDER -> {
                val now = if (clock.isPresent) clock.get().wallMs() else System.currentTimeMillis()
                val quick = f.quick
                val from = if (quick != null) (now - quick.durationMs).coerceAtLeast(0) else f.fromMs
                val to = if (quick != null) now else f.toMs
                if (from == null || to == null || from > to) return null
                ReplaySource.RecorderRange(from, to, f.sims)
            }
            SourceKind.FILE -> {
                if (!decode) return null
                val capture = captures.firstOrNull { it.id == f.captureId } ?: return null
                ReplaySource.File(capture)
            }
        }
        return ReplayRequest(source, chosen)
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
    }
}
