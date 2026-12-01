package dev.nightjar.mast.research.testrule.corpus

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.research.home.ResearchIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.Optional
import javax.inject.Inject

/** Whether the corpus tables can be read. */
enum class CorpusAvailability { LOADING, NOT_AVAILABLE, READY }

/** The state of the last import. */
sealed interface ImportState {
    data object Idle : ImportState

    data object Working : ImportState

    data class Done(val name: String, val attackLabels: Int, val benignLabels: Int) : ImportState

    /** A trace with the same capture hash is already stored. Nothing was added. */
    data class Duplicate(val name: String) : ImportState

    data class Refused(val kind: ZipProblemKind, val detail: String?) : ImportState

    data class BadLabels(val problems: List<LabelProblem>) : ImportState

    /** The store refused the write, or the file could not be opened. */
    data object Failed : ImportState
}

/** The state of a corpus run. */
sealed interface RunState {
    data object Idle : RunState

    data class Running(val done: Int, val total: Int) : RunState

    /** The run finished. [failedTraces] names the traces that the runner could not decode. */
    data class Finished(val failedTraces: List<String>) : RunState

    /** No run was written: no trace could be replayed, or the store refused the write. */
    data class Failed(val failedTraces: List<String>) : RunState
}

/**
 * The corpus part of the test-a-rule screen.
 *
 * @property runnerAvailable False when no replay runner is in this build. Import still works.
 * @property selected The keys ([AnalyzerVersion.key]) of the versions for the next run.
 * @property export The report JSON that waits for the share sheet, or null.
 */
data class CorpusUiState(
    val availability: CorpusAvailability = CorpusAvailability.LOADING,
    val runnerAvailable: Boolean = false,
    val traces: List<CorpusTrace> = emptyList(),
    val analyzers: List<AnalyzerVersion> = emptyList(),
    val selected: Set<String> = emptySet(),
    val import: ImportState = ImportState.Idle,
    val run: RunState = RunState.Idle,
    val lastRun: CorpusRun? = null,
    val export: String? = null,
) {
    /** True when "Run corpus" can start. */
    val canRun: Boolean
        get() = availability == CorpusAvailability.READY && runnerAvailable && traces.isNotEmpty() &&
            selected.isNotEmpty() && run !is RunState.Running && import != ImportState.Working

    /** True when the report can be exported. */
    val canExport: Boolean get() = lastRun != null
}

private data class Local(
    val analyzers: List<AnalyzerVersion>? = null,
    val selected: Set<String> = emptySet(),
    val focus: String? = null,
    val import: ImportState = ImportState.Idle,
    val run: RunState = RunState.Idle,
    val export: String? = null,
)

/** The versions that start selected: those of the focused analyzer, else every version. */
private fun initialSelection(versions: List<AnalyzerVersion>, focus: String?): Set<String> {
    val focused = versions.filter { it.analyzerId == focus }
    return (focused.ifEmpty { versions }).map { it.key }.toSet()
}

/** Corpus import, the corpus run and the report export. All work runs off the main thread. */
@HiltViewModel
class CorpusViewModel internal constructor(
    private val store: CorpusStore?,
    private val runner: CorpusReplayRunner?,
    private val opener: DocumentOpener?,
    private val io: CoroutineDispatcher,
    private val nowMs: () -> Long,
) : ViewModel() {
    @Inject
    internal constructor(
        store: Optional<CorpusStore>,
        runner: Optional<CorpusReplayRunner>,
        opener: DocumentOpener,
        @ResearchIo io: CoroutineDispatcher,
        clock: Optional<Clock>,
    ) : this(
        store.orElse(null),
        runner.orElse(null),
        opener,
        io,
        clock.map<() -> Long> { c -> { c.wallMs() } }.orElse { System.currentTimeMillis() },
    )

    private val local = MutableStateFlow(Local())
    private val work = Mutex()

    private val traces = store?.traces()
        ?.map<List<CorpusTrace>, List<CorpusTrace>?> { it }
        ?.onStart { emit(null) }
        ?.catch { if (it is CancellationException) throw it else emit(emptyList()) }
        ?: flowOf(null)

    private val lastRun = store?.latestRun()
        ?.catch { if (it is CancellationException) throw it else emit(null) }
        ?: flowOf(null)

    val uiState: StateFlow<CorpusUiState> = combine(traces, lastRun, local) { traces, run, local ->
        CorpusUiState(
            availability = when {
                store == null -> CorpusAvailability.NOT_AVAILABLE
                traces == null -> CorpusAvailability.LOADING
                else -> CorpusAvailability.READY
            },
            runnerAvailable = runner != null && local.analyzers != null,
            traces = traces.orEmpty(),
            analyzers = local.analyzers.orEmpty(),
            selected = local.selected,
            import = local.import,
            run = local.run,
            lastRun = run,
            export = local.export,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MS), CorpusUiState())

    init {
        if (runner != null) {
            viewModelScope.launch {
                val list = try {
                    withContext(io) { runner.analyzers() }.distinctBy { it.key }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                // Every version starts selected, so that one tap runs the whole corpus. A focused
                // analyzer starts alone.
                local.update { it.copy(analyzers = list, selected = initialSelection(list.orEmpty(), it.focus)) }
            }
        }
    }

    /**
     * Opens the screen for one analyzer: its versions are the only ones selected for the next run.
     * A null or unknown [analyzerId] leaves the selection as it is.
     */
    fun focusAnalyzer(analyzerId: String?) {
        if (analyzerId == null) return
        local.update { state ->
            val versions = state.analyzers
            if (versions == null) {
                state.copy(focus = analyzerId)
            } else {
                state.copy(focus = analyzerId, selected = initialSelection(versions, analyzerId))
            }
        }
    }

    /** Selects or clears one analyzer version for the next run. */
    fun toggleAnalyzer(key: String) {
        local.update { state ->
            if (state.analyzers.orEmpty().none { it.key == key }) return@update state
            val selected = if (key in state.selected) state.selected - key else state.selected + key
            state.copy(selected = selected)
        }
    }

    /** Imports the zip at [uri], picked through the Storage Access Framework. */
    fun importZip(uri: Uri) {
        val opener = opener ?: return
        startImport { opener.open(uri) }
    }

    /** Imports a zip from [open]. Internal for tests. */
    internal fun startImport(open: () -> InputStream?) {
        val store = store ?: return
        if (local.value.import == ImportState.Working) return
        local.update { it.copy(import = ImportState.Working) }
        viewModelScope.launch {
            val result = work.withLock { runImport(store, open) }
            local.update { it.copy(import = result) }
        }
    }

    private suspend fun runImport(store: CorpusStore, open: () -> InputStream?): ImportState = try {
        val read = withContext(io) {
            open()?.use { readCorpusZip(it) }
        }
        when (read) {
            null -> ImportState.Failed
            is ZipResult.Refused -> ImportState.Refused(read.kind, read.detail)
            is ZipResult.BadLabels -> ImportState.BadLabels(read.problems)
            is ZipResult.Ok -> {
                val trace = read.trace
                if (store.findBySha(trace.sha256) != null) {
                    ImportState.Duplicate(trace.captureName)
                } else {
                    store.addTrace(trace, nowMs())
                    val attacks = trace.labels.count { it.attack }
                    ImportState.Done(trace.captureName, attacks, trace.labels.size - attacks)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ImportState.Failed
    }

    /** Replays every stored trace through the selected versions, scores them and writes the run. */
    fun runCorpus() {
        val store = store ?: return
        val runner = runner ?: return
        val state = uiState.value
        if (!state.canRun) return
        val versions = state.analyzers.filter { it.key in state.selected }
        val traces = state.traces
        local.update { it.copy(run = RunState.Running(0, traces.size)) }
        viewModelScope.launch {
            val result = work.withLock { replayAll(store, runner, versions, traces) }
            local.update { it.copy(run = result) }
        }
    }

    private suspend fun replayAll(
        store: CorpusStore,
        runner: CorpusReplayRunner,
        versions: List<AnalyzerVersion>,
        traces: List<CorpusTrace>,
    ): RunState {
        val failed = mutableListOf<String>()
        val replayed = mutableListOf<CorpusTrace>()
        val findings = mutableListOf<CorpusFinding>()
        traces.forEachIndexed { index, trace ->
            try {
                val capture = store.capture(trace.id)
                if (capture == null) {
                    failed += trace.name
                } else {
                    val found = withContext(io) { runner.replay(trace.id, trace.format, capture, versions) }
                    findings += found.filter { it.traceId == trace.id }
                    replayed += trace
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed += trace.name
            }
            local.update { it.copy(run = RunState.Running(index + 1, traces.size)) }
        }
        if (replayed.isEmpty()) return RunState.Failed(failed)
        val scores = scoreCorpus(versions, replayed.map { LabelledTrace(it.id, it.labels) }, findings)
        return try {
            store.writeRun(nowMs(), replayed.map { it.id }, scores)
            RunState.Finished(failed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            RunState.Failed(failed)
        }
    }

    /** Builds the report JSON of the latest run. The screen opens the share sheet with it. */
    fun exportReport() {
        val state = uiState.value
        val run = state.lastRun ?: return
        local.update { it.copy(export = corpusReportJson(run, state.traces)) }
    }

    /** The share sheet opened (or failed to open): the export is no longer pending. */
    fun exportHandled() {
        local.update { it.copy(export = null) }
    }

    /** Clears the import and run results from the screen. */
    fun dismissResult() {
        local.update { state ->
            state.copy(
                import = if (state.import == ImportState.Working) state.import else ImportState.Idle,
                run = if (state.run is RunState.Running) state.run else RunState.Idle,
            )
        }
    }

    private companion object {
        const val STOP_MS = 5_000L
    }
}
