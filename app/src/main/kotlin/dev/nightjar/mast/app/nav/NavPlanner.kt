package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute

/** The navigation state that a decision needs. */
internal data class NavSnapshot(
    /** A sheet is open over the current destination. */
    val sheetOpen: Boolean,
    /** The current destination is inside the nested research graph. */
    val inResearch: Boolean,
    /** A destination is below the current one on the back stack. */
    val canPop: Boolean,
)

/** What the shell does for one navigation request. [ShellNavigator] applies it. */
internal sealed interface NavCommand {
    /** Show [sheet] over the current destination. The back stack does not change. */
    data class ShowSheet(val sheet: SheetRoute) : NavCommand

    /** Close the open sheet. */
    data object CloseSheet : NavCommand

    /**
     * Open the screen [route] (single top). [closeSheet] closes an open sheet first.
     * [leaveResearch] removes the whole nested research graph from the back stack first.
     */
    data class ShowScreen(val route: Route, val closeSheet: Boolean, val leaveResearch: Boolean) : NavCommand

    /** Open the nested research graph, then [then] inside it when it is not null. */
    data class EnterResearch(val then: ResearchRoute?, val closeSheet: Boolean) : NavCommand

    /** Open [route] inside the nested research graph, which is already open. */
    data class ShowResearchScreen(val route: ResearchRoute, val closeSheet: Boolean) : NavCommand

    /** Go back one destination. */
    data object PopBack : NavCommand

    /** Nothing is below the current destination: leave the app. */
    data object Exit : NavCommand

    /** Do nothing. [reason] is a developer message, not user text. */
    data class Ignore(val reason: String) : NavCommand
}

/**
 * Decides what each navigation request does. It is pure, so unit tests cover every case.
 *
 * Rules:
 * - A route without a destination opens its fallback ([RouteFallback]) when one has a destination.
 *   Else it is ignored. It never crashes the app.
 * - A sheet route opens as a sheet. It never goes on the back stack.
 * - Opening a screen closes an open sheet first.
 * - Opening a screen outside the research graph from inside it removes the research graph from
 *   the back stack, so leaving research clears its nested graph.
 */
internal object NavPlanner {

    fun open(route: Route, destinations: ShellDestinations, state: NavSnapshot): NavCommand {
        val target = RouteFallback.resolve(route) { hasDestination(it, destinations) }
            ?: return NavCommand.Ignore(
                if (route is SheetRoute) {
                    "No sheet destination for ${route::class.nameForMessages()}."
                } else {
                    "No destination for ${route::class.nameForMessages()}."
                },
            )
        return openResolved(target, destinations, state)
    }

    private fun hasDestination(route: Route, destinations: ShellDestinations): Boolean = when {
        route is SheetRoute -> destinations.hasSheet(route::class)
        route == Route.Research -> destinations.researchStart != null || destinations.hasScreen(route::class)
        else -> destinations.hasScreen(route::class)
    }

    private fun openResolved(route: Route, destinations: ShellDestinations, state: NavSnapshot): NavCommand {
        if (route is SheetRoute) {
            return if (destinations.hasSheet(route::class)) {
                NavCommand.ShowSheet(route)
            } else {
                NavCommand.Ignore("No sheet destination for ${route::class.nameForMessages()}.")
            }
        }
        if (route == Route.Research && destinations.researchStart != null) {
            return when {
                !state.inResearch -> NavCommand.EnterResearch(then = null, closeSheet = state.sheetOpen)
                state.sheetOpen -> NavCommand.CloseSheet
                else -> NavCommand.Ignore("The research graph is already open.")
            }
        }
        return if (destinations.hasScreen(route::class)) {
            NavCommand.ShowScreen(route, closeSheet = state.sheetOpen, leaveResearch = state.inResearch)
        } else {
            NavCommand.Ignore("No destination for ${route::class.nameForMessages()}.")
        }
    }

    fun open(route: ResearchRoute, destinations: ShellDestinations, state: NavSnapshot): NavCommand {
        val start = destinations.researchStart
            ?: return NavCommand.Ignore("No graph declares the research graph.")
        if (!destinations.hasResearchScreen(route::class)) {
            return NavCommand.Ignore("No research destination for ${route::class.nameForMessages()}.")
        }
        return if (state.inResearch) {
            NavCommand.ShowResearchScreen(route, closeSheet = state.sheetOpen)
        } else {
            NavCommand.EnterResearch(then = route.takeIf { it != start }, closeSheet = state.sheetOpen)
        }
    }

    fun back(state: NavSnapshot): NavCommand = when {
        state.sheetOpen -> NavCommand.CloseSheet
        state.canPop -> NavCommand.PopBack
        else -> NavCommand.Exit
    }
}
