package dev.nightjar.mast.research.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.research.captures.CaptureLibrary
import dev.nightjar.mast.research.plugins.PluginStore
import dev.nightjar.mast.research.qmi.QmiCatalogue
import dev.nightjar.mast.research.testrule.corpus.CorpusStore
import dev.nightjar.mast.research.testrule.ui.TestRuleLanding
import dev.nightjar.mast.research.testrule.ui.TestRuleTab
import dev.nightjar.mast.ui.design.chart.core.MessageRateData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** The chart tab. */
enum class RateWindow { LIVE, DAY }

/** What the rate chart knows. */
sealed interface RateChart {
    /** No rate source is in this build. */
    data object NotAvailable : RateChart

    /** The source has not answered yet, or it failed. */
    data object Unknown : RateChart

    data class Known(val series: RateSeries) : RateChart
}

/**
 * The short facts at the end of the home rows. A fact that is null is not known, and the row shows
 * none: an unknown count never reads as zero.
 */
data class HomeFacts(
    val captures: Int? = null,
    val traces: Int? = null,
    val pluginsOn: Int? = null,
    val qmiMessages: Int? = null,
)

/**
 * The state of the Research home.
 *
 * @property loading True until research mode is read.
 * @property researchMode Research mode is on. While it is off, no tool opens.
 * @property turnsOffAtMs The wall-clock time at which research mode turns off, or null while it is off.
 */
data class ResearchHomeUiState(
    val loading: Boolean = true,
    val researchMode: Boolean = false,
    val turnsOffAtMs: Long? = null,
    val window: RateWindow = RateWindow.LIVE,
    val chart: RateChart = RateChart.Unknown,
    val facts: HomeFacts = HomeFacts(),
)

/** The Research home: the research mode switch with its auto-off time, the rate chart and the row facts. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ResearchHomeViewModel @Inject constructor(
    private val mode: ResearchModeStore,
    private val rates: Optional<ModemRateSource>,
    autoOff: ResearchAutoOff,
    private val clock: Optional<Clock>,
    library: Optional<CaptureLibrary>,
    plugins: PluginStore,
    corpus: Optional<CorpusStore>,
    qmi: QmiCatalogue,
    private val landing: TestRuleLanding,
) : ViewModel() {
    private val window = MutableStateFlow(RateWindow.LIVE)

    private val enabled: Flow<Boolean> = mode.enabled.catch { error ->
        if (error is CancellationException) throw error
        emit(false)
    }

    private val turnsOffAt: Flow<Long?> = autoOff.turnsOffAtWallMs().catch { error ->
        if (error is CancellationException) throw error
        emit(null)
    }

    private val chart: Flow<RateChart> = combine(enabled, window) { on, w -> on to w }
        .flatMapLatest { (on, w) ->
            when {
                !on -> flowOf(RateChart.Unknown)
                !rates.isPresent -> flowOf(RateChart.NotAvailable)
                else -> (if (w == RateWindow.LIVE) rates.get().live() else rates.get().lastDay())
                    .map<MessageRateData, RateChart> { data -> RateChart.Known(RateSeries.of(data, startOf(data))) }
                    .onStart { emit(RateChart.Unknown) }
                    .catch { error ->
                        if (error is CancellationException) throw error
                        emit(RateChart.Unknown)
                    }
            }
        }

    private val facts: Flow<HomeFacts> = combine(
        countOf(if (library.isPresent) library.get().captures() else null),
        countOf(if (corpus.isPresent) corpus.get().traces() else null),
        countOf(plugins.plugins().map { list -> list.filterNot { it.disabled } }),
    ) { captures, traces, pluginsOn ->
        HomeFacts(
            captures = captures,
            traces = traces,
            pluginsOn = pluginsOn,
            qmiMessages = qmi.services.sumOf { it.messages.size }.takeIf { it > 0 },
        )
    }

    val uiState: StateFlow<ResearchHomeUiState> = combine(enabled, turnsOffAt, window, chart, facts) { on, offAt, w, c, f ->
        ResearchHomeUiState(loading = false, researchMode = on, turnsOffAtMs = if (on) offAt else null, window = w, chart = c, facts = f)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), ResearchHomeUiState())

    /** Turns research mode on. */
    fun enableResearchMode() {
        viewModelScope.launch { mode.setEnabled(true) }
    }

    /** Turns research mode off. The tools close with it. */
    fun disableResearchMode() {
        viewModelScope.launch { mode.setEnabled(false) }
    }

    fun selectWindow(value: RateWindow) {
        window.value = value
    }

    /** Asks the Rule test screen to open on [tab]. The Plug-ins row uses it. */
    fun requestTab(tab: TestRuleTab) = landing.request(tab)

    private fun startOf(data: MessageRateData): Long? {
        val now = if (clock.isPresent) clock.get().wallMs() else System.currentTimeMillis()
        val spanMs = data.bins.size.toLong() * data.binSeconds * MS_PER_SECOND
        return (now - spanMs).takeIf { it >= 0 }
    }

    /** The size of each list of [source], or null when the source is missing or fails. */
    private fun <T> countOf(source: Flow<List<T>>?): Flow<Int?> =
        source?.map<List<T>, Int?> { it.size }
            ?.catch { error ->
                if (error is CancellationException) throw error
                emit(null)
            }
            ?: flowOf(null)

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000
        private const val MS_PER_SECOND: Long = 1_000
    }
}
