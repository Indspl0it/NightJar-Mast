package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.serializer

/**
 * Which frozen routes have no destination.
 *
 * The full route lists come from the serial descriptors of the sealed [Route] and
 * [ResearchRoute] types, so a new route in the frozen model shows up here without a change to
 * the shell. Each registry already refuses a second destination for a route, so a route has
 * either one destination or none.
 *
 * A route without its own destination counts as covered when its [RouteFallback] chain reaches a
 * destination. It is then listed in [fallbackRoutes], not in [missingRoutes].
 *
 * @property routeListReadable False when the shell could not read a route list. Coverage is
 *   then unknown, and [complete] is false.
 * @property fallbackRoutes The routes without their own destination that open a fallback.
 */
internal data class RouteCoverage(
    val routeListReadable: Boolean,
    val missingRoutes: List<String>,
    val missingResearchRoutes: List<String>,
    val fallbackRoutes: List<String> = emptyList(),
) {
    /** True only when both lists were read and every route has a destination. */
    val complete: Boolean
        get() = routeListReadable && missingRoutes.isEmpty() && missingResearchRoutes.isEmpty()
}

/** Compares the destinations in [destinations] with the full route lists. */
internal fun routeCoverage(destinations: ShellDestinations): RouteCoverage {
    val routes = sealedSubtypeNames(serializer<Route>().descriptor)
    val researchRoutes = sealedSubtypeNames(serializer<ResearchRoute>().descriptor)
    if (routes == null || researchRoutes == null) {
        return RouteCoverage(
            routeListReadable = false,
            missingRoutes = emptyList(),
            missingResearchRoutes = emptyList(),
        )
    }
    val registered = destinations.registeredRouteNames
    val registeredResearch = destinations.registeredResearchRouteNames
    val (fallback, missing) = routes.filterNot { it in registered }
        .partition { RouteFallback.reachesByType(it, registered) }
    return RouteCoverage(
        routeListReadable = true,
        missingRoutes = missing.sorted(),
        missingResearchRoutes = researchRoutes.filterNot { it in registeredResearch }.sorted(),
        fallbackRoutes = fallback.sorted(),
    )
}

/**
 * The serial names of every concrete subtype of a sealed type, or null when [descriptor] is not
 * a sealed descriptor with at least one subtype. A class without a custom serial name uses its
 * qualified class name, which is what the frozen route model does.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun sealedSubtypeNames(descriptor: SerialDescriptor): List<String>? {
    if (descriptor.kind != PolymorphicKind.SEALED || descriptor.elementsCount < 2) return null
    // A sealed descriptor has two elements: "type" and "value". "value" lists the subtypes.
    val subtypes = descriptor.getElementDescriptor(1)
    val names = (0 until subtypes.elementsCount).map { subtypes.getElementName(it) }
    return names.takeIf { it.isNotEmpty() }
}
