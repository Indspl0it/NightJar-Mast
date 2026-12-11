package dev.nightjar.mast.app.nav

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import dev.nightjar.mast.app.deeplink.DeepLinkPlan
import dev.nightjar.mast.app.shell.ShellViewModel
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.nested
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.core.api.ui.sheet
import dev.nightjar.mast.store.lock.LockState
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.onboarding.di.FirstRunStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Optional
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The navigation host with test graphs. The plain application class keeps Hilt out of these tests. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ShellNavHostTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var navigator: FeatureNavigator? = null
    private val shownIncidents = mutableListOf<Long>()
    private var exitCalls = 0
    private val sheetStores = mutableListOf<ViewModelStore>()
    private val sheetProbes = mutableListOf<SheetProbe>()
    private val probeFactory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = SheetProbe() as T
    }

    /** A view model that notes when its store is cleared. */
    class SheetProbe : ViewModel() {
        var cleared = false

        override fun onCleared() {
            cleared = true
        }
    }

    private fun nav(): FeatureNavigator = checkNotNull(navigator) { "No destination has shown yet." }

    private fun graphs(): List<FeatureGraph> = listOf(
        TestGraph("status") {
            screen<Route.Status> { _, n ->
                navigator = n
                Box(Modifier.testTag("status"))
            }
        },
        TestGraph("incident") {
            screen<Route.Incident> { route, n ->
                navigator = n
                shownIncidents += route.incidentId
                Box(Modifier.testTag("incident-${route.incidentId}"))
            }
        },
        TestGraph("settings") {
            screen<Route.Settings> { _, n ->
                navigator = n
                Box(Modifier.testTag("settings"))
            }
        },
        TestGraph("protect") {
            sheet<Route.ShieldSheet> { route, n ->
                navigator = n
                val owner = checkNotNull(LocalViewModelStoreOwner.current)
                remember(owner) {
                    sheetStores += owner.viewModelStore
                    val probe = ViewModelProvider(owner.viewModelStore, probeFactory)["probe", SheetProbe::class.java]
                    sheetProbes += probe
                    probe
                }
                Box(Modifier.testTag("shield-${route.featureId}"))
            }
        },
        TestGraph("research") {
            nested<Route.Research>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.LiveLog> { _, n ->
                    navigator = n
                    Box(Modifier.testTag("live-log"))
                }
                screen<ResearchRoute.Replay> { _, n ->
                    navigator = n
                    Box(Modifier.testTag("replay"))
                }
            }
        },
    )

    private fun setHost(
        destinations: ShellDestinations = ShellDestinations.build(graphs()),
        pendingDeepLink: DeepLinkPlan? = null,
        onDeepLinkConsumed: () -> Unit = {},
    ): NavHostControllerHolder {
        val holder = NavHostControllerHolder()
        val sheet = mutableStateOf<SheetRoute?>(null)
        holder.sheet = sheet
        composeRule.setContent {
            NjMastTheme(content = withShellViewModel {
                val controller = rememberNavController()
                holder.controller = controller
                ShellNavHost(
                    destinations = destinations,
                    navController = controller,
                    openSheet = sheet,
                    pendingDeepLink = pendingDeepLink,
                    onDeepLinkConsumed = onDeepLinkConsumed,
                    onExit = { exitCalls++ },
                )
            })
        }
        composeRule.waitForIdle()
        return holder
    }

    private fun NavHostController.inResearch(): Boolean = currentBackStack.value.any { entry ->
        entry.destination.hierarchy.any { it.hasRoute(Route.Research::class) }
    }

    private fun NavHostController.visibleCount(): Int = currentBackStack.value.count { it.destination !is NavGraph }

    @Test
    fun hostStartsOnStatus() {
        setHost()

        composeRule.onNodeWithTag("status").assertExists()
    }

    @Test
    fun screenRouteIsDecodedWithItsArguments() {
        setHost()

        composeRule.runOnIdle { nav().navigate(Route.Incident(7)) }

        composeRule.onNodeWithTag("incident-7").assertExists()
        assertEquals(listOf(7L), shownIncidents.distinct())
    }

    @Test
    fun everySheetOpeningGetsItsOwnViewModelStoreThatIsClearedOnClose() {
        setHost()

        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g")) }
        composeRule.onNodeWithTag("shield-block_2g").assertExists()
        composeRule.runOnIdle { nav().back() }
        composeRule.onNodeWithTag("shield-block_2g").assertDoesNotExist()
        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g")) }
        composeRule.onNodeWithTag("shield-block_2g").assertExists()

        composeRule.runOnIdle {
            assertEquals(2, sheetStores.size)
            assertTrue(sheetStores[0] !== sheetStores[1])
            assertTrue(sheetProbes[0].cleared)
            assertTrue(sheetProbes[0] !== sheetProbes[1])
            assertFalse(sheetProbes[1].cleared)
        }
    }

    @Test
    fun sheetShowsOverTheScreenAndNeverPushesARoute() {
        val holder = setHost()
        val before = composeRule.runOnIdle { holder.controller().visibleCount() }

        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g")) }

        composeRule.onNodeWithTag("shield-block_2g").assertExists()
        composeRule.onNodeWithTag("status").assertExists()
        composeRule.runOnIdle {
            assertEquals(before, holder.controller().visibleCount())
            assertEquals(Route.ShieldSheet("block_2g"), holder.sheet?.value)
        }
    }

    @Test
    fun backClosesTheSheetThenPopsThenExits() {
        val holder = setHost()
        composeRule.runOnIdle { nav().navigate(Route.Incident(3)) }
        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g")) }

        composeRule.runOnIdle { nav().back() }
        composeRule.onNodeWithTag("shield-block_2g").assertDoesNotExist()
        composeRule.onNodeWithTag("incident-3").assertExists()

        composeRule.runOnIdle { nav().back() }
        composeRule.onNodeWithTag("status").assertExists()
        assertEquals(0, exitCalls)

        composeRule.runOnIdle { nav().back() }
        composeRule.runOnIdle {
            assertEquals(1, exitCalls)
            assertNull(holder.sheet?.value)
        }
    }

    @Test
    fun openingAScreenFromASheetClosesTheSheet() {
        val holder = setHost()
        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g")) }

        composeRule.runOnIdle { nav().navigate(Route.Settings) }

        composeRule.onNodeWithTag("settings").assertExists()
        composeRule.runOnIdle { assertNull(holder.sheet?.value) }
    }

    @Test
    fun leavingResearchClearsItsNestedGraph() {
        val holder = setHost()
        composeRule.runOnIdle { nav().navigate(ResearchRoute.Replay) }
        composeRule.onNodeWithTag("replay").assertExists()
        composeRule.runOnIdle { assertTrue(holder.controller().inResearch()) }

        composeRule.runOnIdle { nav().navigate(Route.Settings) }

        composeRule.onNodeWithTag("settings").assertExists()
        composeRule.runOnIdle { assertFalse(holder.controller().inResearch()) }
        // Back from settings goes to status, not into research.
        composeRule.runOnIdle { nav().back() }
        composeRule.onNodeWithTag("status").assertExists()
    }

    @Test
    fun researchEntryOpensItsStartDestination() {
        setHost()

        composeRule.runOnIdle { nav().navigate(Route.Research) }

        composeRule.onNodeWithTag("live-log").assertExists()
    }

    @Test
    fun routeWithoutDestinationDoesNotCrash() {
        val holder = setHost()

        composeRule.runOnIdle {
            nav().navigate(Route.Health)
            nav().navigate(Route.LockdownSheet())
            nav().navigate(ResearchRoute.Capture)
        }

        composeRule.onNodeWithTag("status").assertExists()
        composeRule.runOnIdle { assertNull(holder.sheet?.value) }
    }

    @Test
    fun deepLinkOpensOnceAndIsConsumed() {
        var consumed = 0
        setHost(pendingDeepLink = DeepLinkPlan(listOf(Route.Incident(5))), onDeepLinkConsumed = { consumed++ })

        composeRule.onNodeWithTag("incident-5").assertExists()
        composeRule.runOnIdle { assertEquals(1, consumed) }
    }

    @Test
    fun deepLinkWaitsWhileLockedAndOpensAfterUnlock() {
        var consumed = 0
        var lockState by mutableStateOf<LockState>(LockState.Locked)
        val destinations = ShellDestinations.build(graphs())
        composeRule.setContent {
            NjMastTheme(content = withShellViewModel {
                ShellRoot(
                    destinations = destinations,
                    lockState = lockState,
                    credentialSetup = CredentialSetup.READY,
                    pendingDeepLink = DeepLinkPlan(listOf(Route.Incident(4))),
                    onDeepLinkConsumed = { consumed++ },
                    onUnlock = {},
                    onOpenSecuritySettings = {},
                    onExit = {},
                )
            })
        }
        // Still pending, so the activity saves it on a rotation before the unlock.
        composeRule.onNodeWithTag("incident-4").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, consumed) }

        composeRule.runOnIdle { lockState = LockState.Unlocked }

        composeRule.onNodeWithTag("incident-4").assertExists()
        composeRule.runOnIdle { assertEquals(1, consumed) }
    }

    @Test
    fun deepLinkToAMissingDestinationIsIgnored() {
        var consumed = 0
        setHost(pendingDeepLink = DeepLinkPlan(listOf(Route.Health)), onDeepLinkConsumed = { consumed++ })

        composeRule.onNodeWithTag("status").assertExists()
        composeRule.runOnIdle { assertEquals(1, consumed) }
    }

    @Test
    fun noUsableStartShowsAnEmptySurface() {
        setHost(destinations = ShellDestinations.build(emptyList()))

        composeRule.onNodeWithTag("status").assertDoesNotExist()
        assertNull(navigator)
    }

    @Test
    fun backStackAndOpenSheetSurviveStateRestore() {
        val restoration = StateRestorationTester(composeRule)
        val destinations = ShellDestinations.build(graphs())
        restoration.setContent {
            NjMastTheme(content = withShellViewModel {
                ShellRoot(
                    destinations = destinations,
                    lockState = LockState.Off,
                    credentialSetup = CredentialSetup.READY,
                    pendingDeepLink = null,
                    onDeepLinkConsumed = {},
                    onUnlock = {},
                    onOpenSecuritySettings = {},
                    onExit = {},
                )
            })
        }
        composeRule.runOnIdle { nav().navigate(Route.Incident(9)) }
        composeRule.runOnIdle { nav().navigate(Route.ShieldSheet("block_2g", 1)) }
        composeRule.onNodeWithTag("shield-block_2g").assertExists()

        restoration.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithTag("incident-9").assertExists()
        composeRule.onNodeWithTag("shield-block_2g").assertExists()
    }

    /**
     * Wraps [content] in a view model store owner that can create the shell view model. The test
     * activity has no Hilt factory, so the default factory could not create it. The fake has no
     * sources: the badge stays hidden.
     */
    private fun withShellViewModel(content: @Composable () -> Unit): @Composable () -> Unit = {
        val owner = remember {
            object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
                override val viewModelStore = ViewModelStore()
                override val defaultViewModelProviderFactory = viewModelFactory {
                    initializer {
                        ShellViewModel(
                            Optional.empty(),
                            Optional.empty(),
                            object : FirstRunStore {
                                override val complete = flowOf(true)

                                override suspend fun markComplete() = Unit
                            },
                            Dispatchers.Unconfined,
                        )
                    }
                }
                override val defaultViewModelCreationExtras: CreationExtras = CreationExtras.Empty
            }
        }
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner, content = content)
    }

    /** Holds what the composition created, for checks from the test thread. */
    private class NavHostControllerHolder {
        var controller: NavHostController? = null
        var sheet: MutableState<SheetRoute?>? = null

        fun controller(): NavHostController = checkNotNull(controller)
    }
}
