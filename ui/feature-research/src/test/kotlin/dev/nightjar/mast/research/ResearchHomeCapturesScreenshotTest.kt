package dev.nightjar.mast.research

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.research.captures.CaptureAction
import dev.nightjar.mast.research.captures.CaptureFailure
import dev.nightjar.mast.research.captures.CaptureKind
import dev.nightjar.mast.research.captures.CapturesActions
import dev.nightjar.mast.research.captures.CapturesScreen
import dev.nightjar.mast.research.captures.CapturesUiState
import dev.nightjar.mast.research.captures.DevExport
import dev.nightjar.mast.research.captures.SavedCapture
import dev.nightjar.mast.research.home.HOME_ENTRIES
import dev.nightjar.mast.research.home.HomeFacts
import dev.nightjar.mast.research.home.HomeItem
import dev.nightjar.mast.research.home.RateChart
import dev.nightjar.mast.research.home.RateSeries
import dev.nightjar.mast.research.home.RateWindow
import dev.nightjar.mast.research.home.ResearchHomeScreen
import dev.nightjar.mast.research.home.ResearchHomeUiState
import dev.nightjar.mast.research.nav.ResearchTool
import dev.nightjar.mast.research.nav.ResearchToolGroup
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the Research home and the Captures screen, one for each state, in the shared matrix (dark and
 * light). The data is synthetic with fixed times. The rule fixes the zone and the locale.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class ResearchHomeCapturesScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = 1400.dp) { content() }

    private class StubTool(override val route: ResearchRoute) : ResearchTool {
        override val id: String = route.toString()
        override val titleRes: Int = 0
        override val summaryRes: Int = 0
        override val icon: String = "terminal"
        override val order: Int = 0
        override val group: ResearchToolGroup = ResearchToolGroup.OBSERVE

        @Composable
        override fun Content(route: ResearchRoute, navigator: FeatureNavigator) = Unit
    }

    private val allTools: List<HomeItem> = HOME_ENTRIES.map { HomeItem(it, StubTool(routeOf(it.routeType))) }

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

    private val liveSeries = RateSeries(
        totals = List(75) { i -> 170 + (i * 37 % 60) + if (i == 38 || i == 39) 240 else 0 },
        binSeconds = 1,
        startMs = 1_700_000_000_000,
    )

    private val facts = HomeFacts(captures = 6, traces = 3, pluginsOn = 2, qmiMessages = 32)

    @Composable
    private fun home(state: ResearchHomeUiState, items: List<HomeItem> = allTools) {
        ResearchHomeScreen(
            state = state,
            items = items,
            onSettings = {},
            onMode = {},
            onWindow = {},
            onOpen = {},
            zone = ZoneOffset.UTC,
        )
    }

    @Test
    fun homeLoading() = golden("research_home_loading") { home(ResearchHomeUiState(loading = true)) }

    @Test
    fun homeOff() = golden("research_home_off") { home(ResearchHomeUiState(loading = false)) }

    @Test
    fun homeOn() = golden("research_home_on") {
        home(
            ResearchHomeUiState(
                loading = false,
                researchMode = true,
                turnsOffAtMs = 1_700_000_000_000 + 20 * 60 * 1000,
                chart = RateChart.Known(liveSeries),
                facts = facts,
            ),
        )
    }

    @Test
    fun homeOnDayWindow() = golden("research_home_on_day") {
        home(
            ResearchHomeUiState(
                loading = false,
                researchMode = true,
                turnsOffAtMs = 1_700_000_000_000 + 20 * 60 * 1000,
                window = RateWindow.DAY,
                chart = RateChart.Known(RateSeries(List(96) { i -> if (i in 30..34) null else 3_000 + i * 20 }, 900, 1_699_900_000_000)),
                facts = facts,
            ),
        )
    }

    @Test
    fun homeOnChartWaiting() = golden("research_home_on_chart_unknown") {
        home(ResearchHomeUiState(loading = false, researchMode = true, turnsOffAtMs = 1_700_000_000_000, chart = RateChart.Unknown))
    }

    @Test
    fun homeOnNoRateSource() = golden("research_home_on_no_rate_source") {
        home(ResearchHomeUiState(loading = false, researchMode = true, turnsOffAtMs = 1_700_000_000_000, chart = RateChart.NotAvailable))
    }

    @Test
    fun homeOnToolsMissing() = golden("research_home_on_tools_missing") {
        home(
            ResearchHomeUiState(loading = false, researchMode = true, turnsOffAtMs = 1_700_000_000_000, chart = RateChart.Unknown),
            items = HOME_ENTRIES.map { HomeItem(it, null) },
        )
    }

    private val noActions = CapturesActions({}, {}, {}, {}, {}, {})

    private val captures = listOf(
        SavedCapture("1", "Live log 13:57 to 14:02", CaptureKind.LIVE_LOG, 1_700_000_100_000, 4_200_000),
        SavedCapture("2", "Live log 12:10 to 12:15", CaptureKind.LIVE_LOG, 1_700_000_000_000, 3_800_000),
        SavedCapture("3", "lab-run-26.qmdl", CaptureKind.IMPORTED, 1_699_990_000_000, 11_600_000),
    )

    @Composable
    private fun capturesScreen(state: CapturesUiState) {
        CapturesScreen(state = state, onBack = {}, actions = noActions, zone = ZoneOffset.UTC)
    }

    @Test
    fun capturesList() = golden("research_captures_list") {
        capturesScreen(CapturesUiState(loading = false, available = true, captures = captures))
    }

    @Test
    fun capturesBusy() = golden("research_captures_busy") {
        capturesScreen(CapturesUiState(loading = false, available = true, captures = captures, busyId = "2"))
    }

    @Test
    fun capturesEmpty() = golden("research_captures_empty") {
        capturesScreen(CapturesUiState(loading = false, available = true))
    }

    @Test
    fun capturesLoading() = golden("research_captures_loading") {
        capturesScreen(CapturesUiState(loading = true, available = true))
    }

    @Test
    fun capturesNotAvailable() = golden("research_captures_not_available") {
        capturesScreen(CapturesUiState(loading = false, available = false, export = DevExport.NotAvailable))
    }

    @Test
    fun capturesListFailed() = golden("research_captures_list_failed") {
        capturesScreen(CapturesUiState(loading = false, available = true, listFailed = true))
    }

    @Test
    fun capturesShareFailed() = golden("research_captures_share_failed") {
        capturesScreen(
            CapturesUiState(
                loading = false,
                available = true,
                captures = captures,
                failure = CaptureFailure(CaptureAction.SHARE, "Live log 12:10 to 12:15"),
            ),
        )
    }

    @Test
    fun capturesOpenRefused() = golden("research_captures_open_failed") {
        capturesScreen(
            CapturesUiState(
                loading = false,
                available = true,
                captures = captures,
                failure = CaptureFailure(CaptureAction.OPEN, "lab-run-26.qmdl"),
            ),
        )
    }

    @Test
    fun capturesExportRunning() = golden("research_captures_export_running") {
        capturesScreen(CapturesUiState(loading = false, available = true, captures = captures, export = DevExport.Running))
    }

    @Test
    fun capturesExportEmpty() = golden("research_captures_export_empty") {
        capturesScreen(CapturesUiState(loading = false, available = true, captures = captures, export = DevExport.Empty))
    }

    @Test
    fun capturesExportFailed() = golden("research_captures_export_failed") {
        capturesScreen(CapturesUiState(loading = false, available = true, captures = captures, export = DevExport.Failed))
    }
}
