package dev.nightjar.mast.app.nav

import androidx.compose.runtime.MutableState
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.ui.FeatureNavigator

/**
 * The [FeatureNavigator] that every destination gets.
 *
 * [NavPlanner] decides what a request does. This class only applies the decision to the
 * navigation controller and to the open-sheet state. Call it on the main thread, as Compose
 * click handlers do.
 */
internal class ShellNavigator(
    private val destinations: ShellDestinations,
    private val navController: NavController,
    private val openSheet: MutableState<SheetRoute?>,
    private val onExit: () -> Unit,
) : FeatureNavigator {

    override fun navigate(route: Route) {
        apply(NavPlanner.open(route, destinations, snapshot()))
    }

    override fun navigate(route: ResearchRoute) {
        apply(NavPlanner.open(route, destinations, snapshot()))
    }

    override fun back() {
        apply(NavPlanner.back(snapshot()))
    }

    /**
     * Opens a deep-link plan: back to the start destination, then each screen of [backStack] in
     * order, then [sheet] over the top screen. A route without a destination is left out, as for
     * any other request.
     */
    fun openPlan(backStack: List<Route>, sheet: SheetRoute?) {
        openSheet.value = null
        navController.popBackStack(navController.graph.findStartDestination().id, inclusive = false)
        backStack.forEach(::navigate)
        sheet?.let(::navigate)
    }

    private fun snapshot(): NavSnapshot {
        val current = navController.currentBackStackEntry?.destination
        return NavSnapshot(
            sheetOpen = openSheet.value != null,
            inResearch = current?.hierarchy?.any { it.hasRoute(Route.Research::class) } == true,
            canPop = navController.previousBackStackEntry != null,
        )
    }

    private fun apply(command: NavCommand) {
        when (command) {
            is NavCommand.ShowSheet -> openSheet.value = command.sheet
            NavCommand.CloseSheet -> openSheet.value = null
            is NavCommand.ShowScreen -> {
                if (command.closeSheet) openSheet.value = null
                navController.navigate(command.route) {
                    launchSingleTop = true
                    if (command.leaveResearch) {
                        popUpTo(Route.Research::class) { inclusive = true }
                    }
                }
            }
            is NavCommand.EnterResearch -> {
                if (command.closeSheet) openSheet.value = null
                navController.navigate(Route.Research) { launchSingleTop = true }
                command.then?.let { navController.navigate(it) { launchSingleTop = true } }
            }
            is NavCommand.ShowResearchScreen -> {
                if (command.closeSheet) openSheet.value = null
                navController.navigate(command.route) { launchSingleTop = true }
            }
            NavCommand.PopBack -> navController.popBackStack()
            NavCommand.Exit -> onExit()
            is NavCommand.Ignore -> NjLog.w(TAG, command.reason)
        }
    }

    private companion object {
        const val TAG = "NightJarNav"
    }
}
