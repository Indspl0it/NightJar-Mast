package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * One pending request to open a route, from outside the composition.
 *
 * Only the debug walkthrough entry posts here; a release build has no poster, so the request
 * stays null and the shell does nothing. The shell opens the request through its normal
 * navigator, so the same planner rules apply as for a tap.
 */
internal object RouteRequests {
    private val pending = MutableStateFlow<Any?>(null)

    /** The pending [Route] or [ResearchRoute], or null. */
    val requests: StateFlow<Any?> = pending.asStateFlow()

    /** Asks the shell to open [route], which is a [Route] or a [ResearchRoute]. */
    fun post(route: Any) {
        require(route is Route || route is ResearchRoute) { "not a route: $route" }
        pending.value = route
    }

    /** Clears [route] once the shell has opened it. */
    fun consumed(route: Any) {
        pending.compareAndSet(route, null)
    }
}
