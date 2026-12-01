package dev.nightjar.mast.research.livelog.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.research.livelog.data.ConsoleBuffer
import dev.nightjar.mast.research.livelog.data.ConsoleFilter
import dev.nightjar.mast.research.livelog.data.ConsoleLine
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.data.ConsoleSources
import dev.nightjar.mast.research.livelog.data.RegexProblem
import dev.nightjar.mast.research.livelog.data.SliceFailure
import dev.nightjar.mast.research.livelog.data.SliceResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * The visible lines at one moment. Equality is identity, so that the state never compares
 * 10,000 lines. [rows] groups identical lines that came one after the other. It is built once per
 * snapshot, when the view model takes the snapshot, not on each draw.
 */
class LineSnapshot(val lines: List<ConsoleLine>, val stored: Int) {
    val rows: List<LogRow> = buildLogRows(lines)

    companion object {
        val EMPTY: LineSnapshot = LineSnapshot(emptyList(), 0)
    }
}

/** Where "Save last 5 minutes" is. */
sealed interface SliceState {
    data object Idle : SliceState

    data object Saving : SliceState

    /** A result to show once in the snackbar. [id] grows, so the same result can show again. */
    data class Done(val result: SliceResult, val id: Long) : SliceState
}

/**
 * The state of the live console.
 *
 * @property available False when no stream is in this build.
 * @property paused The view is frozen. The buffer keeps filling.
 * @property showIdentifiers Identifiers show in full. For this screen visit only, never stored.
 */
data class LiveLogUiState(
    val available: Boolean = false,
    val snapshot: LineSnapshot = LineSnapshot.EMPTY,
    val filter: ConsoleFilter = ConsoleFilter(),
    val regexProblem: RegexProblem? = null,
    val paused: Boolean = false,
    val showIdentifiers: Boolean = false,
    val canSlice: Boolean = false,
    val slice: SliceState = SliceState.Idle,
)

private data class Controls(
    val filter: ConsoleFilter,
    val paused: Boolean,
    val showIdentifiers: Boolean,
    val slice: SliceState,
)

/**
 * The live console. The subscription to the streams runs only while the screen collects the
 * state, so it ends when the screen leaves composition.
 */
@HiltViewModel
class LiveLogViewModel @Inject constructor(
    private val sources: ConsoleSources,
) : ViewModel() {
    private val buffer = ConsoleBuffer()
    private val filter = MutableStateFlow(ConsoleFilter())
    private val paused = MutableStateFlow(false)
    private val showIdentifiers = MutableStateFlow(false)
    private val slice = MutableStateFlow<SliceState>(SliceState.Idle)
    private var sliceCount = 0L

    /**
     * A new view after a line, a filter change or a pause change. No timer paces it: the wake-up
     * channel and the flow are conflated, so a fast stream makes one view for all the lines that
     * came while the screen took the last one. With no event it waits and draws nothing.
     */
    private val snapshots: Flow<Pair<LineSnapshot, RegexProblem?>> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch {
            sources.lines()
                .catch { error -> if (error is CancellationException) throw error }
                .collect {
                    buffer.add(it)
                    wake.trySend(Unit)
                }
        }
        launch { filter.collect { wake.trySend(Unit) } }
        launch { paused.collect { wake.trySend(Unit) } }
        var seen = -1L
        var frozen = LineSnapshot.EMPTY
        while (true) {
            wake.receive()
            buffer.setFilter(filter.value)
            val version = buffer.changes
            if (!paused.value && version != seen) {
                seen = version
                frozen = LineSnapshot(buffer.visibleLines(), buffer.size)
            }
            send(frozen to buffer.regexProblem)
        }
    }.conflate()

    private val controls: Flow<Controls> = combine(filter, paused, showIdentifiers, slice) { f, p, s, c ->
        Controls(f, p, s, c)
    }

    val uiState: StateFlow<LiveLogUiState> = combine(snapshots, controls) { (snapshot, problem), c ->
        LiveLogUiState(
            available = sources.available,
            snapshot = snapshot,
            filter = c.filter,
            regexProblem = problem,
            paused = c.paused,
            showIdentifiers = c.showIdentifiers,
            canSlice = sources.canSlice,
            slice = c.slice,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        LiveLogUiState(available = sources.available, canSlice = sources.canSlice),
    )

    fun toggleSource(source: ConsoleSource) {
        val now = filter.value.sources
        filter.value = filter.value.copy(sources = if (source in now) now - source else now + source)
    }

    /** Shows one SIM slot, or all with null. */
    fun setSim(sim: Int?) {
        filter.value = filter.value.copy(sim = sim)
    }

    fun setText(text: String) {
        filter.value = filter.value.copy(text = text.take(MAX_INPUT))
    }

    /** Sets the log code or SSID filter from hex (`0xB0C0` or `B0C0`) or decimal text. Bad text clears it. */
    fun setCode(text: String) {
        filter.value = filter.value.copy(code = parseCode(text))
    }

    fun setRegex(text: String) {
        filter.value = filter.value.copy(regex = text.take(MAX_INPUT))
    }

    fun setPaused(value: Boolean) {
        paused.value = value
    }

    fun setShowIdentifiers(value: Boolean) {
        showIdentifiers.value = value
    }

    /** Saves the last 5 minutes. Does nothing while a save runs. */
    fun saveLastFiveMinutes() {
        if (slice.value == SliceState.Saving || !sources.canSlice) return
        slice.value = SliceState.Saving
        viewModelScope.launch {
            val result = try {
                sources.saveLast(SLICE_MINUTES)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                NjLog.w("NightJarResearch", "Save last minutes failed: ${error::class.java.simpleName}.", error)
                SliceResult.Failed(SliceFailure.UNKNOWN)
            }
            slice.value = SliceState.Done(result, ++sliceCount)
        }
    }

    /** The snackbar showed the result. */
    fun sliceShown() {
        if (slice.value is SliceState.Done) slice.value = SliceState.Idle
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        const val SLICE_MINUTES: Int = 5
        const val MAX_INPUT: Int = 200

        fun parseCode(text: String): Int? {
            val clean = text.trim()
            if (clean.isEmpty()) return null
            return if (clean.startsWith("0x", ignoreCase = true)) {
                clean.drop(2).toIntOrNull(HEX)
            } else {
                clean.toIntOrNull() ?: clean.toIntOrNull(HEX)
            }?.takeIf { it >= 0 }
        }

        private const val HEX = 16
    }
}
