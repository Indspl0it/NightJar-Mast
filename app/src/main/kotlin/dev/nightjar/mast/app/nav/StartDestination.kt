package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.Route

/**
 * The routes that can be the first destination, in order of preference. Each one has no
 * required argument. Status is the home screen. The others are fallbacks for builds where the
 * status graph is missing, so the shell still opens on a screen that exists.
 */
private val startCandidates: List<Route> = listOf(
    Route.Status,
    Route.Welcome,
    Route.Protect,
    Route.Timeline(),
    Route.Map(),
    Route.Health,
    Route.Settings,
)

/**
 * Returns the first destination of the navigation host: the first entry of the candidate list
 * that has a destination. Returns null when no candidate has one. The shell then shows an empty
 * themed surface and never builds a navigation host without a start.
 */
internal fun startDestinationFor(destinations: ShellDestinations): Route? =
    startCandidates.firstOrNull { destinations.hasScreen(it::class) }
