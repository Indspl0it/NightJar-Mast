package dev.nightjar.mast.app.shell

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.navigation
import androidx.navigation.compose.rememberNavController
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.reflect.KClass

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ShellChromeTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var nav: NavHostController
    private var monitoring by mutableStateOf<MonitoringState?>(null)
    private var monitoringOpened = 0

    /** The shell with a navigation host of the five tabs, a research graph and two detail screens. */
    private fun showShell(unread: Int? = null) {
        compose.setContent {
            NjMastTheme {
                nav = rememberNavController()
                val state = nav.collectShellNavState()
                val shown = state as? ShellNavState.Shown
                ShellChrome(
                    selectedTab = shown?.tab,
                    atRoot = shown?.atRoot ?: true,
                    unread = unread,
                    monitoring = monitoring,
                    snackbarHostState = remember { SnackbarHostState() },
                    onSelectTab = { nav.selectTab(it, shown?.tab, shown?.atRoot ?: false) },
                    onOpenMonitoring = { monitoringOpened++ },
                ) {
                    NavHost(navController = nav, startDestination = Route.Status) {
                        composable<Route.Status> { Text("status screen") }
                        composable<Route.Timeline> { Text("timeline screen") }
                        composable<Route.Map> { Text("map screen") }
                        composable<Route.Protect> { Text("protect screen") }
                        composable<Route.Incident> { Text("incident screen") }
                        composable<Route.Settings> { Text("settings screen") }
                        composable<Route.Welcome> { Text("welcome screen") }
                        composable<Route.Week> { Text("week screen") }
                        navigation(startDestination = ResearchRoute.Home, route = Route.Research::class) {
                            composable<ResearchRoute.Home> { Text("research start") }
                            composable<ResearchRoute.LiveLog> { Text("research probe") }
                        }
                    }
                }
            }
        }
    }

    private fun isAt(route: KClass<out Route>): Boolean =
        nav.currentBackStackEntry?.destination?.hasRoute(route) == true

    @Test
    fun `the bar shows the five tabs and selects the tab that shows`() {
        showShell()

        compose.onNodeWithContentDescription("Status").assertIsSelected()
        compose.onNodeWithContentDescription("Timeline").assertExists()
        compose.onNodeWithContentDescription("Map").assertExists()
        compose.onNodeWithContentDescription("Protect").assertExists()
        compose.onNodeWithContentDescription("Research").assertExists()
    }

    @Test
    fun `tapping a tab opens it`() {
        showShell()

        compose.onNodeWithContentDescription("Map").performClick()

        compose.onNodeWithText("map screen").assertExists()
        compose.onNodeWithContentDescription("Map").assertIsSelected()
    }

    @Test
    fun `the Research tab opens the research graph and keeps the bar on its screens`() {
        showShell()

        compose.onNodeWithContentDescription("Research").performClick()

        compose.onNodeWithText("research start").assertExists()
        compose.onNodeWithContentDescription("Research").assertIsSelected()
        compose.runOnIdle { nav.navigate(ResearchRoute.LiveLog) }
        compose.onNodeWithText("research probe").assertExists()
        compose.onNodeWithContentDescription("Research").assertIsSelected()
    }

    @Test
    fun `selecting Research again goes back to its first screen`() {
        showShell()
        compose.onNodeWithContentDescription("Research").performClick()
        compose.runOnIdle { nav.navigate(ResearchRoute.LiveLog) }
        compose.onNodeWithText("research probe").assertExists()

        compose.onNodeWithContentDescription("Research").performClick()

        compose.onNodeWithText("research start").assertExists()
        compose.onNodeWithText("research probe").assertDoesNotExist()
    }

    @Test
    fun `the Timeline badge shows the unread count and TalkBack reads it`() {
        showShell(unread = 2)

        compose.onNodeWithContentDescription("Timeline, 2 unread").assertExists()
    }

    @Test
    fun `no badge at zero or when the count is not known`() {
        var unread by mutableStateOf<Int?>(0)
        compose.setContent {
            NjMastTheme {
                ShellChrome(
                    selectedTab = ShellTab.STATUS,
                    unread = unread,
                    snackbarHostState = remember { SnackbarHostState() },
                    onSelectTab = {},
                ) { Text("content") }
            }
        }

        compose.onNodeWithContentDescription("Timeline").assertExists()
        unread = null
        compose.onNodeWithContentDescription("Timeline").assertExists()
        unread = -3
        compose.onNodeWithContentDescription("Timeline").assertExists()
    }

    @Test
    fun `the bar stays on a detail screen and keeps the tab that it opened over`() {
        showShell()
        compose.onNodeWithContentDescription("Timeline").performClick()
        compose.runOnIdle { nav.navigate(Route.Incident(incidentId = 1)) }

        compose.onNodeWithText("incident screen").assertExists()
        compose.onNodeWithContentDescription("Timeline").assertIsSelected()
        compose.onNodeWithContentDescription("Status").assertExists()
    }

    @Test
    fun `a detail screen over Status keeps Status selected`() {
        showShell()
        compose.runOnIdle { nav.navigate(Route.Incident(incidentId = 1)) }

        compose.onNodeWithContentDescription("Status").assertIsSelected()
    }

    @Test
    fun `settings over the Map keeps the Map selected`() {
        showShell()
        compose.onNodeWithContentDescription("Map").performClick()
        compose.runOnIdle { nav.navigate(Route.Settings) }

        compose.onNodeWithText("settings screen").assertExists()
        compose.onNodeWithContentDescription("Map").assertIsSelected()
    }

    @Test
    fun `an old Week route counts as the Timeline tab`() {
        showShell()
        compose.runOnIdle { nav.navigate(Route.Week()) }

        compose.onNodeWithText("week screen").assertExists()
        compose.onNodeWithContentDescription("Timeline").assertIsSelected()
    }

    @Test
    fun `selecting Timeline on an old Week route opens the Timeline root`() {
        showShell()
        compose.onNodeWithContentDescription("Timeline").performClick()
        compose.runOnIdle { nav.navigate(Route.Week()) }
        compose.onNodeWithText("week screen").assertExists()

        compose.onNodeWithContentDescription("Timeline").performClick()

        compose.onNodeWithText("timeline screen").assertExists()
        compose.onNodeWithText("week screen").assertDoesNotExist()
    }

    @Test
    fun `selecting the tab on a detail screen goes back to its root`() {
        showShell()
        compose.onNodeWithContentDescription("Timeline").performClick()
        compose.runOnIdle { nav.navigate(Route.Incident(incidentId = 1)) }

        compose.onNodeWithContentDescription("Timeline").performClick()

        compose.onNodeWithText("timeline screen").assertExists()
        compose.onNodeWithText("incident screen").assertDoesNotExist()
    }

    @Test
    fun `the bar hides on a first run screen`() {
        showShell()
        compose.runOnIdle { nav.navigate(Route.Welcome) }

        compose.onNodeWithText("welcome screen").assertExists()
        compose.onNodeWithContentDescription("Status").assertDoesNotExist()
    }

    @Test
    fun `each tab keeps its own back stack`() {
        showShell()
        compose.runOnIdle {
            nav.selectTab(ShellTab.TIMELINE, ShellTab.STATUS)
        }
        compose.runOnIdle { nav.navigate(Route.Incident(incidentId = 1)) }
        compose.runOnIdle { nav.selectTab(ShellTab.MAP, ShellTab.TIMELINE) }
        compose.onNodeWithText("map screen").assertExists()

        compose.runOnIdle { nav.selectTab(ShellTab.TIMELINE, ShellTab.MAP) }

        compose.onNodeWithText("incident screen").assertExists()
        assertTrue(isAt(Route.Incident::class))
    }

    @Test
    fun `selecting the tab that shows stays on its root`() {
        showShell()
        compose.runOnIdle { nav.selectTab(ShellTab.TIMELINE, ShellTab.STATUS) }

        compose.runOnIdle { nav.selectTab(ShellTab.TIMELINE, ShellTab.TIMELINE, atRoot = true) }

        assertTrue(isAt(Route.Timeline::class))
    }

    @Test
    fun `back from another tab returns to the start tab`() {
        showShell()
        compose.runOnIdle { nav.selectTab(ShellTab.PROTECT, ShellTab.STATUS) }
        assertTrue(isAt(Route.Protect::class))

        compose.runOnIdle { nav.popBackStack() }

        assertTrue(isAt(Route.Status::class))
    }

    @Test
    fun `the strip shows on a tab other than Status when monitoring is not live`() {
        showShell()
        compose.onNodeWithContentDescription("Map").performClick()

        monitoring = MonitoringState.DEGRADED
        compose.onNodeWithText("Limited").assertExists()
        compose.onNodeWithText("· Some sources send no data.").assertExists()
        monitoring = MonitoringState.BLIND
        compose.onNodeWithText("Not monitored").assertExists()
        compose.onNodeWithText("· No source sends data.").assertExists()
        monitoring = MonitoringState.STARTING
        compose.onNodeWithText("Starting").assertExists()
        compose.onNodeWithText("· No data yet.").assertExists()
    }

    @Test
    fun `the strip stays away on Status, when live and when the state is not known`() {
        showShell()
        monitoring = MonitoringState.BLIND
        compose.onNodeWithText("· No source sends data.").assertDoesNotExist()

        compose.onNodeWithContentDescription("Map").performClick()
        compose.onNodeWithText("· No source sends data.").assertExists()
        monitoring = MonitoringState.LIVE
        compose.onNodeWithText("· No source sends data.").assertDoesNotExist()
        compose.onNodeWithText("Live").assertDoesNotExist()
        monitoring = null
        compose.onNodeWithText("Live").assertDoesNotExist()
        compose.onNodeWithText("· Some sources send no data.").assertDoesNotExist()
    }

    @Test
    fun `a tap on the strip opens Monitoring`() {
        showShell()
        compose.onNodeWithContentDescription("Protect").performClick()
        monitoring = MonitoringState.DEGRADED

        compose.onNodeWithText("· Some sources send no data.").performClick()

        assertEquals(1, monitoringOpened)
    }

    @Test
    fun `the strip also shows over a detail screen`() {
        showShell()
        compose.onNodeWithContentDescription("Timeline").performClick()
        compose.runOnIdle { nav.navigate(Route.Incident(incidentId = 1)) }
        monitoring = MonitoringState.DEGRADED

        compose.onNodeWithText("· Some sources send no data.").assertExists()
    }

    @Test
    fun `strip kinds follow the monitoring state and the tab`() {
        assertEquals(ShellStripKind.LIMITED, ShellStripKind.of(MonitoringState.DEGRADED, ShellTab.MAP))
        assertEquals(ShellStripKind.NOT_WATCHING, ShellStripKind.of(MonitoringState.BLIND, ShellTab.RESEARCH))
        assertEquals(ShellStripKind.STARTING, ShellStripKind.of(MonitoringState.STARTING, ShellTab.PROTECT))
        assertFalse(ShellStripKind.of(MonitoringState.DEGRADED, ShellTab.STATUS) != null)
        assertFalse(ShellStripKind.of(MonitoringState.LIVE, ShellTab.MAP) != null)
        assertFalse(ShellStripKind.of(null, ShellTab.MAP) != null)
        assertFalse(ShellStripKind.of(MonitoringState.BLIND, null) != null)
    }
}
