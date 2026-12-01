package dev.nightjar.mast.research.home

import androidx.compose.runtime.Composable
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.captures.CaptureLibrary
import dev.nightjar.mast.research.captures.SavedCapture
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.plugins.PluginStore
import dev.nightjar.mast.research.plugins.StoredPlugin
import dev.nightjar.mast.research.qmi.QmiCatalogue
import dev.nightjar.mast.research.testrule.ui.TestRuleLanding
import dev.nightjar.mast.research.testrule.ui.TestRuleTab
import dev.nightjar.mast.ui.design.chart.core.MessageRateBin
import dev.nightjar.mast.ui.design.chart.core.MessageRateData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ResearchHomeTest {
    private class Mode(on: Boolean = false) : ResearchModeStore {
        val state = MutableStateFlow(on)
        override val enabled: Flow<Boolean> = state
        override suspend fun setEnabled(on: Boolean) {
            state.value = on
        }
    }

    private class Rates : ModemRateSource {
        val liveData = MessageRateData(listOf(MessageRateBin(4, 10), MessageRateBin(null, null)), binSeconds = 1)
        val dayData = MessageRateData(listOf(MessageRateBin(400, 1_000)), binSeconds = 900)
        override fun live(): Flow<MessageRateData> = flowOf(liveData)
        override fun lastDay(): Flow<MessageRateData> = flowOf(dayData)
    }

    private class Library(count: Int) : CaptureLibrary {
        private val list = List(count) { SavedCapture("c$it", "slice $it", dev.nightjar.mast.research.captures.CaptureKind.LIVE_LOG, it.toLong(), 10L) }
        override fun captures(): Flow<List<SavedCapture>> = flowOf(list)
        override suspend fun delete(id: String): Boolean = true
        override suspend fun shareLocation(id: String): String? = null
    }

    private class Plugins(private val list: List<StoredPlugin>) : PluginStore {
        override fun plugins(): Flow<List<StoredPlugin>> = flowOf(list)
        override suspend fun put(id: String, yaml: String) = Unit
        override suspend fun remove(id: String): Boolean = true
        override suspend fun setDisabled(id: String, disabled: Boolean) = Unit
    }

    private class FixedClock(private val wall: Long) : Clock {
        override fun wallMs(): Long = wall
        override fun elapsedNs(): Long = 0L
    }

    private class Tool(
        override val id: String,
        override val route: ResearchRoute,
        override val group: ResearchToolGroup,
        override val showOnHome: Boolean = true,
    ) : ResearchTool {
        override val titleRes: Int = 0
        override val summaryRes: Int = 0
        override val icon: String = "terminal"
        override val order: Int = 0

        @Composable
        override fun Content(route: ResearchRoute, navigator: FeatureNavigator) = Unit
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun autoOff(mode: Mode, clock: Clock? = null) =
        // A dispatcher with its own scheduler that nobody advances: the 20-minute wait never runs here.
        // ResearchAutoOffTest covers it. A dispatcher that shares the runTest scheduler would skip the
        // virtual delay forever while the elapsed clock stands still, and the wait loop would spin.
        ResearchAutoOff(mode, Optional.ofNullable(clock), UnconfinedTestDispatcher(TestCoroutineScheduler()))

    private fun vm(
        mode: Mode,
        rates: ModemRateSource? = null,
        library: CaptureLibrary? = null,
        plugins: List<StoredPlugin> = emptyList(),
        clock: Clock? = null,
        landing: TestRuleLanding = TestRuleLanding(),
    ): ResearchHomeViewModel {
        val off = autoOff(mode, clock)
        off.start()
        return ResearchHomeViewModel(
            mode = mode,
            rates = Optional.ofNullable(rates),
            autoOff = off,
            clock = Optional.ofNullable(clock),
            library = Optional.ofNullable(library),
            plugins = Plugins(plugins),
            corpus = Optional.empty(),
            qmi = QmiCatalogue { null },
            landing = landing,
        )
    }

    @Test
    fun researchModeIsOffUntilTheUserStartsIt() = runTest {
        val mode = Mode()
        val viewModel = vm(mode)
        viewModel.uiState.test {
            assertThat(expectMostRecentItem().researchMode).isFalse()
            viewModel.enableResearchMode()
            assertThat(expectMostRecentItem().researchMode).isTrue()
            viewModel.disableResearchMode()
            assertThat(expectMostRecentItem().researchMode).isFalse()
        }
    }

    @Test
    fun theOffTimeIsTwentyMinutesAfterNowAndGoneWhileOff() = runTest {
        val mode = Mode()
        val viewModel = vm(mode, clock = FixedClock(wall = 1_000_000L))
        viewModel.uiState.test {
            assertThat(expectMostRecentItem().turnsOffAtMs).isNull()
            viewModel.enableResearchMode()
            assertThat(expectMostRecentItem().turnsOffAtMs).isEqualTo(1_000_000L + ResearchAutoOff.IDLE_MILLIS)
            viewModel.disableResearchMode()
            assertThat(expectMostRecentItem().turnsOffAtMs).isNull()
        }
    }

    @Test
    fun theChartFollowsTheSelectedWindow() = runTest {
        val rates = Rates()
        val viewModel = vm(Mode(on = true), rates)
        viewModel.uiState.test {
            val live = expectMostRecentItem().chart as RateChart.Known
            assertThat(live.series.totals).containsExactly(14, null).inOrder()
            assertThat(live.series.nowPerSecond).isEqualTo(14)
            viewModel.selectWindow(RateWindow.DAY)
            val day = expectMostRecentItem().chart as RateChart.Known
            assertThat(day.series.totals).containsExactly(1_400)
            assertThat(day.series.peakPerSecond).isEqualTo(2)
        }
    }

    @Test
    fun withoutARateSourceTheChartSaysNotAvailable() = runTest {
        vm(Mode(on = true)).uiState.test {
            assertThat(expectMostRecentItem().chart).isEqualTo(RateChart.NotAvailable)
        }
    }

    @Test
    fun theRowFactsCountTheSavedData() = runTest {
        val plugins = listOf(
            StoredPlugin("a", "x", disabled = false),
            StoredPlugin("b", "x", disabled = true),
            StoredPlugin("c", "x", disabled = false),
        )
        vm(Mode(on = true), library = Library(6), plugins = plugins).uiState.test {
            val facts = expectMostRecentItem().facts
            assertThat(facts.captures).isEqualTo(6)
            assertThat(facts.pluginsOn).isEqualTo(2)
            assertThat(facts.traces).isNull()
        }
    }

    @Test
    fun theLandingTabIsPassedOnceToTheRuleTestScreen() {
        val landing = TestRuleLanding()
        val viewModel = vm(Mode(on = true), landing = landing)
        viewModel.requestTab(TestRuleTab.PLUGINS)
        assertThat(landing.take()).isEqualTo(TestRuleTab.PLUGINS)
        assertThat(landing.take()).isNull()
    }

    @Test
    fun entriesMatchToolsByRouteAndKeepTheScreenOrder() {
        val items = homeItems(
            listOf(
                Tool("replay-tool", ResearchRoute.Replay, ResearchToolGroup.ANALYSE),
                Tool("rule", ResearchRoute.TestRule(), ResearchToolGroup.ANALYSE),
                Tool("captures", ResearchRoute.Capture, ResearchToolGroup.CAPTURE),
                Tool("corpus", ResearchRoute.CorpusImport, ResearchToolGroup.ANALYSE, showOnHome = false),
                Tool("extra", ResearchRoute.Home, ResearchToolGroup.MODEM),
            ),
        )
        val byKey = items.associate { it.entry.key to it.tool?.id }
        assertThat(byKey["replay"]).isEqualTo("replay-tool")
        assertThat(byKey["live-log"]).isNull()
        // Rule test and Plug-ins share one tool: the plug-ins row opens the same screen on its own tab.
        assertThat(byKey["test-rule"]).isEqualTo("rule")
        assertThat(byKey["plugins"]).isEqualTo("rule")
        assertThat(items.first { it.entry.key == "plugins" }.entry.tab).isEqualTo(TestRuleTab.PLUGINS)
        // Captures and Developer export share the Captures tool.
        assertThat(byKey["captures"]).isEqualTo("captures")
        assertThat(byKey["export"]).isEqualTo("captures")
        // A tool with no home row never shows; an unmatched tool with a row goes to the end of its group.
        assertThat(items.map { it.entry.key }).doesNotContain("corpus")
        assertThat(items.map { it.entry.key }).containsExactly(
            "live-log", "captures", "export", "replay", "test-rule", "plugins", "probe", "log-masks", "nv", "qmi", "extra",
        ).inOrder()
    }

    @Test
    fun theRateSeriesTreatsAMissingDirectionAsUnknown() {
        val data = MessageRateData(
            listOf(MessageRateBin(10, null), MessageRateBin(30, 10), MessageRateBin(null, 5)),
            binSeconds = 10,
        )
        val series = RateSeries.of(data, startMs = 5L)
        assertThat(series.totals).containsExactly(null, 40, null).inOrder()
        assertThat(series.nowPerSecond).isEqualTo(4)
        assertThat(series.averagePerSecond).isEqualTo(4)
        assertThat(series.peakPerSecond).isEqualTo(4)
        assertThat(RateSeries(emptyList(), 1).hasData).isFalse()
    }

    @Test
    fun theBarsAreCutToTheColumnsAndKeepTheLargestBin() {
        val totals = listOf(1, 5, null, null, 2, 9)
        assertThat(RateColumns.decimate(totals, 3)).containsExactly(5, null, 9).inOrder()
        assertThat(RateColumns.decimate(totals, 10)).isEqualTo(totals)
        assertThat(RateColumns.decimate(totals, 0)).isEmpty()
        assertThat(RateColumns.decimate(emptyList(), 4)).isEmpty()
    }
}
