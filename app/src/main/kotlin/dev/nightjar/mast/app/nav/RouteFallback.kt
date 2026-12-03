package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.canonical
import kotlin.reflect.KClass

/**
 * The route that opens when a route has no destination in this build.
 *
 * The redesign renamed some screens and added new ones, and the screens move over one by one.
 * While a screen is missing, its route opens the screen that shows the same thing today, so a
 * link, a notification or a button never leads nowhere:
 *
 * - An old route opens its new route ([canonical]) once the old screen is gone.
 * - A new route opens the closest existing screen until its own screen exists.
 *
 * [NavPlanner] follows the chain until it finds a route with a destination. [routeCoverage]
 * counts a route as covered when its chain reaches a destination, and names it.
 */
internal object RouteFallback {

    /** The longest chain that [NavPlanner] follows. Longer than any chain in [targets]. */
    const val MAX_STEPS: Int = 4

    /**
     * For each route type that has a fallback, the type of the route that [of] returns. The two
     * must agree: a unit test checks it.
     */
    val targets: Map<KClass<out Route>, KClass<out Route>> = mapOf(
        // Old routes: their new route.
        Route.Week::class to Route.Timeline::class,
        Route.Evidence::class to Route.Incident::class,
        Route.Tower::class to Route.Cell::class,
        Route.Radio::class to Route.Sim::class,
        Route.Health::class to Route.Monitoring::class,
        // New routes: the closest existing screen.
        Route.Cell::class to Route.Tower::class,
        Route.Sim::class to Route.Radio::class,
        Route.Monitoring::class to Route.Health::class,
        Route.Check::class to Route.Status::class,
        Route.ChangeLog::class to Route.Protect::class,
        Route.Guide::class to Route.Settings::class,
        Route.RestoreSheet::class to Route.Protect::class,
        Route.MuteSheet::class to Route.Notifications::class,
        Route.PlaceSheet::class to Route.Rules::class,
    )

    /** The next route to try for [route], or null when [route] has no fallback. */
    fun of(route: Route): Route? = when (route) {
        is Route.Week, is Route.Evidence, is Route.Radio, Route.Health -> route.canonical()
        // A tower with a key that the cell route refuses opens the map, as canonical() does.
        is Route.Tower -> route.canonical()
        is Route.Cell -> Route.Tower(route.cellKey)
        is Route.Sim -> Route.Radio(route.simSlot)
        Route.Monitoring -> Route.Health
        // The status screen lists the checks.
        is Route.Check -> Route.Status
        // The Protect screen lists what NightJar changed and holds Restore everything.
        Route.ChangeLog, Route.RestoreSheet -> Route.Protect
        // The settings screen holds the help pages.
        is Route.Guide -> Route.Settings
        // The notification settings hold the alert choices of each check.
        is Route.MuteSheet -> Route.Notifications
        // The places rules add and edit places.
        is Route.PlaceSheet -> Route.Rules(Route.Rules.SECTION_PLACES)
        else -> null
    }

    /**
     * The first route in the chain from [route] that [hasDestination] accepts, [route] itself
     * included, or null when no route in the chain has one. A chain that comes back to a route it
     * already tried stops.
     */
    fun resolve(route: Route, hasDestination: (Route) -> Boolean): Route? {
        val tried = HashSet<Route>()
        var current: Route? = route
        var steps = 0
        while (current != null && steps <= MAX_STEPS && tried.add(current)) {
            if (hasDestination(current)) return current
            current = of(current)
            steps++
        }
        return null
    }

    /**
     * True when the route type named [name] (its serial name) reaches a type in [registered]
     * through [targets]. The type itself is not counted.
     */
    fun reachesByType(name: String, registered: Set<String>): Boolean {
        val byName = targets.entries.associate { (from, to) -> from.qualifiedName to to }
        val tried = HashSet<String>()
        var current: String? = name
        while (current != null && tried.add(current)) {
            val next = byName[current]?.qualifiedName ?: return false
            if (next in registered) return true
            current = next
        }
        return false
    }
}
