package dev.nightjar.mast.app.shell

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.currentBackStackEntryAsState
import dev.nightjar.mast.R
import dev.nightjar.mast.core.api.nav.Route
import kotlin.reflect.KClass

/**
 * The five tabs of the navigation bar, in bar order. The bar is a short bottom bar on a phone and
 * a rail on a tablet.
 *
 * @property routeClass The route type of the tab root. Any value of this type counts as the tab.
 * @property root The route that opens the tab at its root.
 * @property icon The Material Symbols name of the tab icon.
 * @property label The tab label.
 * @property aliasClasses Old route types that still show inside the tab until their screen is gone.
 */
internal enum class ShellTab(
    val routeClass: KClass<out Route>,
    val root: Route,
    val icon: String,
    @StringRes val label: Int,
    val aliasClasses: Set<KClass<out Route>> = emptySet(),
) {
    STATUS(Route.Status::class, Route.Status, "monitor_heart", R.string.app_shell_tab_status),
    TIMELINE(
        Route.Timeline::class,
        Route.Timeline(),
        "view_timeline",
        R.string.app_shell_tab_timeline,
        aliasClasses = setOf(Route.Week::class),
    ),
    MAP(Route.Map::class, Route.Map(), "map", R.string.app_shell_tab_map),
    PROTECT(Route.Protect::class, Route.Protect, "shield", R.string.app_shell_tab_protect),
    RESEARCH(Route.Research::class, Route.Research, "terminal", R.string.app_shell_tab_research),
    ;

    /**
     * True when [destination] is this tab root. An old route that stands in for the tab is not the
     * root: it opens over the root, so a tap on the tab goes back to the root.
     */
    internal fun isRoot(destination: NavDestination): Boolean {
        if (this == RESEARCH) {
            // The root of the research tab is the first screen of the nested research graph.
            val graph = destination.parent ?: return false
            return graph.hasRoute(routeClass) && graph.findStartDestination().id == destination.id
        }
        return destination.hasRoute(routeClass)
    }

    /** True when [destination] is this tab root, an old route of the tab or a screen inside the tab graph. */
    internal fun owns(destination: NavDestination): Boolean =
        isRoot(destination) ||
            aliasClasses.any { destination.hasRoute(it) } ||
            (this == RESEARCH && destination.hierarchy.any { it.hasRoute(routeClass) })

    companion object {
        /**
         * The tab whose root or own screen is [destination], or null for a screen that belongs to no
         * tab (a detail or settings screen) and for the first run screens.
         */
        fun of(destination: NavDestination?): ShellTab? {
            if (destination == null || destination is NavGraph) return null
            return entries.firstOrNull { it.owns(destination) }
        }
    }
}

/** What the navigation bar shows for the current back stack. */
internal sealed interface ShellNavState {
    /** The bar and the rail stay hidden: the first run screens, or nothing is open yet. */
    data object Hidden : ShellNavState

    /**
     * The bar shows with [tab] selected.
     *
     * @property atRoot True on the root of the tab. Detail screens that sit over the tab give
     *   false: the bar stays visible so the user always knows which view they are in.
     */
    data class Shown(val tab: ShellTab, val atRoot: Boolean) : ShellNavState
}

/** Screens of the first run. They fill the window: no bar and no rail. */
private val FIRST_RUN_ROUTES: List<KClass<out Route>> = listOf(
    Route.Welcome::class,
    Route.DeviceCheck::class,
    Route.ChooseLevel::class,
)

/**
 * The bar state for a back stack, bottom entry first. The top screen decides:
 *
 * - A first run screen hides the bar.
 * - A tab root or a screen of a tab graph selects that tab.
 * - Any other screen is a detail screen. It keeps the tab of the nearest tab screen below it, so
 *   an incident that opens over Timeline keeps Timeline selected. With no tab screen below it, the
 *   Status tab stays selected.
 */
internal fun shellNavStateOf(stack: List<NavDestination>): ShellNavState {
    val top = stack.lastOrNull { it !is NavGraph } ?: return ShellNavState.Hidden
    if (FIRST_RUN_ROUTES.any { top.hasRoute(it) }) return ShellNavState.Hidden
    ShellTab.of(top)?.let { return ShellNavState.Shown(it, atRoot = it.isRoot(top)) }
    val below = stack.asReversed().firstNotNullOfOrNull { ShellTab.of(it) }
    return ShellNavState.Shown(below ?: ShellTab.STATUS, atRoot = false)
}

/**
 * The bar state of the back stack of this controller. It changes with the back stack.
 *
 * The screens come from the public back stack of the [ComposeNavigator]: every screen of the
 * shell is a composable destination, also the screens of the research graph. The back stack of
 * the controller itself is restricted to the navigation library. The navigators attach when the
 * graph is set, before the first entry shows, so the state stays hidden until that first entry.
 */
@Composable
internal fun NavController.collectShellNavState(): ShellNavState {
    val top by currentBackStackEntryAsState()
    if (top == null) return ShellNavState.Hidden
    val navigator = remember(this) { navigatorProvider.getNavigator(ComposeNavigator::class.java) }
    val entries by navigator.backStack.collectAsStateWithLifecycle()
    return remember(entries) { shellNavStateOf(entries.map { it.destination }) }
}

/**
 * Opens [tab] from the bar.
 *
 * - The selected tab again ([current] equals [tab]): goes back to the root of the tab. On the
 *   root ([atRoot]) it does nothing. When the root is not on the back stack, it opens the root.
 * - Another tab: saves the back stack of the tab that shows now and restores the saved back stack
 *   of [tab], so each tab keeps its own screens and scroll state.
 */
internal fun NavController.selectTab(tab: ShellTab, current: ShellTab?, atRoot: Boolean = false) {
    if (tab == current) {
        if (atRoot) return
        if (tab == ShellTab.RESEARCH) {
            // The research tab is a nested graph: leave it and enter it again at its first screen.
            navigate(tab.root) { popUpTo(tab.routeClass) { inclusive = true } }
            return
        }
        if (popBackStack(tab.routeClass, inclusive = false)) return
        // The root is not on the back stack. A restore would bring the detail screen back, so open
        // the root clean and drop the saved stack of the tab.
        navigate(tab.root) {
            popUpTo(graph.findStartDestination().id) { saveState = false }
            launchSingleTop = true
            restoreState = false
        }
        return
    }
    navigate(tab.root) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
