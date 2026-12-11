package dev.nightjar.mast.research

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.home.HOME_ENTRIES
import dev.nightjar.mast.research.home.HomeFacts
import dev.nightjar.mast.research.home.HomeItem
import dev.nightjar.mast.research.home.RateChart
import dev.nightjar.mast.research.home.RateSeries
import dev.nightjar.mast.research.home.ResearchHomeScreen
import dev.nightjar.mast.research.home.ResearchHomeUiState
import dev.nightjar.mast.research.home.homeItems
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.ReplayFinding
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.ReplayTotals
import dev.nightjar.mast.research.replay.data.ReplayVerdict
import dev.nightjar.mast.research.replay.data.RunState
import dev.nightjar.mast.research.replay.data.VersionOrigin
import dev.nightjar.mast.research.replay.data.VersionResult
import dev.nightjar.mast.research.replay.ui.QuickRange
import dev.nightjar.mast.research.replay.ui.ReplayActions
import dev.nightjar.mast.research.replay.ui.ReplayForm
import dev.nightjar.mast.research.replay.ui.ReplayScreen
import dev.nightjar.mast.research.replay.ui.ReplayUiState
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.research.R
import dev.nightjar.mast.ui.design.test.NJ_DOCS_TALL_QUALIFIERS
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import java.time.ZoneOffset
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Research tab: one phone screen each, in the dark theme,
 * through the shared harness, plus one tall image of the whole tool list. The data is synthetic with fixed
 * times.
 *
 * Plain test and verify runs skip this class. The record task with a filter on this class writes the images
 * to `build/outputs/docs-screens/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    /**
     * A tool for the list. A row of a home entry takes its text from the entry. A tool without an entry, such
     * as the cell and band lock, adds its own row with its own title at the end of its group.
     */
    private class StubTool(
        override val route: ResearchRoute,
        override val id: String = route.toString(),
        override val titleRes: Int = 0,
        override val icon: String = "terminal",
        override val group: ResearchToolGroup = ResearchToolGroup.OBSERVE,
    ) : ResearchTool {
        override val summaryRes: Int = 0
        override val order: Int = 0

        @Composable
        override fun Content(route: ResearchRoute, navigator: FeatureNavigator) = Unit
    }

    private fun routeOf(type: kotlin.reflect.KClass<out ResearchRoute>?): ResearchRoute = when (type) {
        ResearchRoute.LiveLog::class -> ResearchRoute.LiveLog
        ResearchRoute.Capture::class -> ResearchRoute.Capture
        ResearchRoute.Replay::class -> ResearchRoute.Replay
        ResearchRoute.TestRule::class -> ResearchRoute.TestRule()
        ResearchRoute.ProbeWizard::class -> ResearchRoute.ProbeWizard
        ResearchRoute.LogMasks::class -> ResearchRoute.LogMasks
        ResearchRoute.NvExplorer::class -> ResearchRoute.NvExplorer
        else -> ResearchRoute.QmiConsole
    }

    /** Every tool of the app build: one for each home entry, plus the cell and band lock. */
    private val allTools: List<HomeItem> = homeItems(
        HOME_ENTRIES.map { StubTool(routeOf(it.routeType)) }.distinctBy { it.route::class } +
            StubTool(
                route = ResearchRoute.CellBandLock,
                id = "cell-band-lock",
                titleRes = R.string.research_lock_title,
                icon = "lock",
                group = ResearchToolGroup.MODEM,
            ),
    )

    private val on = ResearchHomeUiState(
        loading = false,
        researchMode = true,
        turnsOffAtMs = START_MS + 20 * 60 * 1000,
        chart = RateChart.Known(
            RateSeries(
                totals = List(75) { i -> 170 + (i * 37 % 60) + if (i == 38 || i == 39) 240 else 0 },
                binSeconds = 1,
                startMs = START_MS,
            ),
        ),
        facts = HomeFacts(captures = 6, traces = 3, pluginsOn = 2, qmiMessages = 32),
    )

    @Composable
    private fun home(state: ResearchHomeUiState) {
        ResearchHomeScreen(
            state = state,
            items = allTools,
            onSettings = {},
            onMode = {},
            onWindow = {},
            onOpen = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun researchOff() = screenshots.njDocsScreenshot("research") { home(ResearchHomeUiState(loading = false)) }

    @Test
    fun researchOn() = screenshots.njDocsScreenshot("research-on") { home(on) }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun researchOnWhole() = screenshots.njDocsScreenshot("research-on-whole", tall = true) { home(on) }

    /**
     * A finished replay of the last 7 days over three detectors: two with findings and one with no input in
     * the range, so the result shows the totals, the input count of each detector and the empty-input line.
     */
    @Composable
    private fun replayResult() {
        val downgrade = AnalyzerVersion("network_downgrade", "Network type downgrade", "3", VersionOrigin.BUNDLED)
        val identity = AnalyzerVersion("identity_request", "IMSI requests", "2", VersionOrigin.BUNDLED)
        val nullCipher = AnalyzerVersion("null_cipher", "Null cipher", "2", VersionOrigin.BUNDLED)
        val versions = listOf(downgrade, identity, nullCipher)
        val fromMs = START_MS - WEEK_MS
        val request = ReplayRequest(ReplaySource.RecorderRange(fromMs = fromMs, toMs = START_MS), versions)
        ReplayScreen(
            state = ReplayUiState(
                loading = false,
                runnerAvailable = true,
                catalogAvailable = true,
                versions = versions,
                form = ReplayForm(quick = QuickRange.WEEK, selected = versions.map { it.key }),
                run = RunState.Done(
                    request = request,
                    results = listOf(
                        VersionResult(
                            version = downgrade,
                            findings = listOf(
                                ReplayFinding("d1", START_MS - 2 * DAY_MS - 3_600_000, "Network type downgrade", ReplayVerdict.WORTH_A_LOOK),
                                ReplayFinding("d2", START_MS - 5 * DAY_MS, "Network type downgrade", ReplayVerdict.INFO),
                            ),
                            inputEvents = 842,
                        ),
                        VersionResult(
                            version = identity,
                            findings = listOf(
                                ReplayFinding("i1", START_MS - DAY_MS - 7_200_000, "IMSI request", ReplayVerdict.INFO),
                            ),
                            inputEvents = 37,
                        ),
                        VersionResult(version = nullCipher, findings = emptyList(), inputEvents = 0),
                    ),
                    totals = ReplayTotals(
                        eventsRead = 18_420,
                        eventsReplayed = 18_391,
                        eventsUndecodable = 29,
                        segments = 2,
                        fromMs = fromMs,
                        toMs = START_MS,
                        runId = 14,
                    ),
                ),
                canRun = true,
            ),
            onBack = {},
            actions = ReplayActions({}, {}, { _, _ -> }, {}, {}, {}, {}, { _, _ -> }, {}, {}, {}),
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    @Config(sdk = [DesignFixtures.SDK], qualifiers = NJ_DOCS_TALL_QUALIFIERS)
    fun replayResultWhole() = screenshots.njDocsScreenshot("replay-result-whole", tall = true) { replayResult() }

    private companion object {
        /** A fixed time for the chart, the turn-off time and the end of the replay range. */
        const val START_MS = 1_700_000_000_000L

        const val DAY_MS = 24L * 60 * 60 * 1000
        const val WEEK_MS = 7 * DAY_MS
    }
}
