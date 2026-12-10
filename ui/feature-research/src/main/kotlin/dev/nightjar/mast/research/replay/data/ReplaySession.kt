package dev.nightjar.mast.research.replay.data

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/** The state of the replay run. */
sealed interface RunState {
    data object Idle : RunState

    data class Running(val request: ReplayRequest, val fraction: Float) : RunState

    data class Done(
        val request: ReplayRequest,
        val results: List<VersionResult>,
        val totals: ReplayTotals = ReplayTotals(),
    ) : RunState

    data class Failed(val request: ReplayRequest, val reason: String, val decodeError: Boolean) : RunState

    data class Cancelled(val request: ReplayRequest) : RunState
}

/**
 * Owns the replay run, so that leaving the screen does not stop it. Only Cancel stops a run. It
 * lives as long as the process.
 *
 * A run that fails never keeps partial findings: a failed decode gives no findings.
 */
@Singleton
class ReplaySession internal constructor(
    private val runner: Optional<ReplayRunner>,
    private val catalog: Optional<AnalyzerCatalog>,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(
        runner: Optional<ReplayRunner>,
        catalog: Optional<AnalyzerCatalog>,
        @DefaultDispatcher dispatcher: CoroutineDispatcher,
    ) : this(runner, catalog, CoroutineScope(SupervisorJob() + dispatcher))

    private val state = MutableStateFlow<RunState>(RunState.Idle)
    private val imported = MutableStateFlow<List<ImportedCapture>>(emptyList())
    @Volatile
    private var job: Job? = null
    private val openRequest = AtomicReference<String?>(null)

    val run: StateFlow<RunState> = state.asStateFlow()

    /** The files imported in this process, newest first. */
    val captures: StateFlow<List<ImportedCapture>> = imported.asStateFlow()

    val runnerAvailable: Boolean get() = runner.isPresent
    val catalogAvailable: Boolean get() = catalog.isPresent

    /** True when the bridge can decode files. False without a runner. */
    val canDecodeFiles: Flow<Boolean> =
        if (runner.isPresent) runner.get().canDecodeFiles.catch { emit(false) } else flowOf(false)

    suspend fun versions(): List<AnalyzerVersion> = if (!catalog.isPresent) {
        emptyList()
    } else {
        try {
            catalog.get().versions().distinctBy { it.key }.sortedWith(compareBy({ it.title }, { it.version }))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun addCapture(capture: ImportedCapture) {
        imported.update { list -> listOf(capture) + list.filterNot { it.id == capture.id } }
    }

    /** Takes the capture with [id] out of the list of imported files. */
    fun removeCapture(id: String) {
        imported.update { list -> list.filterNot { it.id == id } }
    }

    /**
     * Asks the replay screen to open with [capture] selected as its file source. The Captures screen
     * calls it before it opens Replay. The replay screen takes the request once with [takeOpenRequest].
     */
    fun requestOpen(capture: ImportedCapture) {
        addCapture(capture)
        openRequest.set(capture.id)
    }

    /** The capture ID that [requestOpen] asked for, once. A second call gives null until the next request. */
    fun takeOpenRequest(): String? = openRequest.getAndSet(null)

    /** Starts [request]. Returns false while another run is running or without a runner. */
    fun start(request: ReplayRequest): Boolean {
        if (!runner.isPresent) return false
        // One atomic step, so two quick taps cannot start two runs.
        val starting = RunState.Running(request, 0f)
        while (true) {
            val current = state.value
            if (current is RunState.Running) return false
            if (state.compareAndSet(current, starting)) break
        }
        job = scope.launch {
            try {
                runner.get().run(request).collect { progress ->
                    state.value = when (progress) {
                        is ReplayProgress.Running -> RunState.Running(request, progress.fraction.coerceIn(0f, 1f))
                        is ReplayProgress.Done -> RunState.Done(request, progress.results, progress.totals)
                        is ReplayProgress.Failed -> {
                            NjLog.w(TAG, "Replay failed: decodeError=${progress.decodeError}, reason=${progress.reason}.")
                            RunState.Failed(request, progress.reason, progress.decodeError)
                        }
                    }
                }
                if (state.value is RunState.Running) {
                    NjLog.w(TAG, "Replay ended without a result.")
                    state.value = RunState.Failed(request, "no result", decodeError = false)
                }
            } catch (error: CancellationException) {
                state.value = RunState.Cancelled(request)
                throw error
            } catch (error: Exception) {
                NjLog.w(TAG, "Replay failed: ${error.javaClass.simpleName}.")
                state.value = RunState.Failed(request, error.javaClass.simpleName, decodeError = false)
            }
        }
        return true
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    /** Clears a finished run. */
    fun clear() {
        if (state.value !is RunState.Running) state.value = RunState.Idle
    }
}

/** The replay sources. Until the recorder and analyzer modules bind them, replay says "Not available yet". */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class ReplayDataModule {
    @BindsOptionalOf
    abstract fun runner(): ReplayRunner

    @BindsOptionalOf
    abstract fun catalog(): AnalyzerCatalog

    @Binds
    abstract fun cipher(cipher: KeystoreStreamCipher): StreamCipher
}

private const val TAG = "ReplaySession"
