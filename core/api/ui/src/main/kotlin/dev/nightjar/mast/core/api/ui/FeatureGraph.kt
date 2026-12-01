package dev.nightjar.mast.core.api.ui

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import kotlin.reflect.KClass

/**
 * A feature module's set of navigation destinations.
 *
 * A feature module supplies its graph through a Hilt `@IntoSet` binding of this interface. The app
 * shell collects the set and calls [register] once for each graph when it builds its navigation
 * host. The shell has no other code for a feature, and a feature module never depends on the
 * shell.
 *
 * Each [Route] type has exactly one destination across all graphs. The shell refuses a second
 * destination for the same route type: the [DestinationRegistry] throws
 * [IllegalArgumentException].
 *
 * This contract does not name a navigation library. The shell maps each registered destination
 * to its own navigation host.
 *
 * @since apiLevel 1
 */
public interface FeatureGraph {
    /**
     * The stable ID of this graph, for example `status`. The shell uses it in error messages and
     * to sort the graphs, so that the registration order does not depend on the set order.
     *
     * @since apiLevel 1
     */
    public val id: String

    /**
     * Adds the destinations of this graph to [registry].
     *
     * The shell calls this function one time. The function only declares destinations. It does
     * not read data and does not navigate.
     *
     * @since apiLevel 1
     */
    public fun register(registry: DestinationRegistry)
}

/**
 * The receiver that a [FeatureGraph] uses to declare its destinations.
 *
 * The app shell supplies the implementation. Each function throws [IllegalArgumentException]
 * when its route type already has a destination in any graph.
 *
 * @since apiLevel 1
 */
public interface DestinationRegistry {
    /**
     * Declares a full-screen destination for the route type [route].
     *
     * [route] must not be a [SheetRoute] type. The shell calls [content] with the decoded route
     * value and a [FeatureNavigator].
     *
     * @throws IllegalArgumentException when [route] is a [SheetRoute] type, or when [route]
     *   already has a destination.
     * @since apiLevel 1
     */
    public fun <T : Route> screen(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    )

    /**
     * Declares a sheet destination for the sheet route type [route].
     *
     * The shell shows a sheet as a modal bottom sheet over the current destination. A sheet never
     * goes on the back stack. The sheet calls [FeatureNavigator.back] to close itself.
     *
     * @throws IllegalArgumentException when [route] already has a destination.
     * @since apiLevel 1
     */
    public fun <T : SheetRoute> sheet(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    )

    /**
     * Declares the nested research graph with the entry route type [route] and the first
     * destination [startDestination].
     *
     * The only accepted entry route is [Route.Research]. [builder] declares the [ResearchRoute]
     * destinations inside the nested graph. When the user leaves the nested graph, the shell
     * removes all of its destinations from the back stack.
     *
     * @throws IllegalArgumentException when [route] is not the [Route.Research] type, or when
     *   the nested graph is already declared.
     * @since apiLevel 1
     */
    public fun <T : Route> nested(
        route: KClass<T>,
        startDestination: ResearchRoute,
        builder: NestedDestinationRegistry.() -> Unit,
    )
}

/**
 * The receiver that declares the destinations inside the nested research graph.
 *
 * The app shell supplies the implementation.
 *
 * @since apiLevel 1
 */
public interface NestedDestinationRegistry {
    /**
     * Declares a full-screen destination inside the nested graph for the route type [route].
     *
     * Each [ResearchRoute] type has exactly one destination. The shell calls [content] with the
     * decoded route value and a [FeatureNavigator].
     *
     * @throws IllegalArgumentException when [route] already has a destination.
     * @since apiLevel 1
     */
    public fun <T : ResearchRoute> screen(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    )
}

/**
 * Declares a full-screen destination for the route type [T].
 *
 * @see DestinationRegistry.screen
 * @since apiLevel 1
 */
public inline fun <reified T : Route> DestinationRegistry.screen(
    noinline content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    screen(T::class, content)
}

/**
 * Declares a sheet destination for the sheet route type [T].
 *
 * @see DestinationRegistry.sheet
 * @since apiLevel 1
 */
public inline fun <reified T : SheetRoute> DestinationRegistry.sheet(
    noinline content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    sheet(T::class, content)
}

/**
 * Declares the nested research graph with the entry route type [T].
 *
 * @see DestinationRegistry.nested
 * @since apiLevel 1
 */
public inline fun <reified T : Route> DestinationRegistry.nested(
    startDestination: ResearchRoute,
    noinline builder: NestedDestinationRegistry.() -> Unit,
) {
    nested(T::class, startDestination, builder)
}

/**
 * Declares a full-screen destination inside the nested graph for the route type [T].
 *
 * @see NestedDestinationRegistry.screen
 * @since apiLevel 1
 */
public inline fun <reified T : ResearchRoute> NestedDestinationRegistry.screen(
    noinline content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    screen(T::class, content)
}

/**
 * The navigation actions that a destination can request from the app shell.
 *
 * A destination gets this value from the shell. It never holds a navigation controller itself.
 *
 * @since apiLevel 1
 */
public interface FeatureNavigator {
    /**
     * Opens the destination for [route]. A [SheetRoute] opens as a sheet over the current
     * destination.
     *
     * @since apiLevel 1
     */
    public fun navigate(route: Route)

    /**
     * Opens the destination for [route] inside the nested research graph. The shell opens the
     * nested graph first when it is not open.
     *
     * @since apiLevel 1
     */
    public fun navigate(route: ResearchRoute)

    /**
     * Closes the current sheet, or goes back one destination when no sheet is open.
     *
     * @since apiLevel 1
     */
    public fun back()
}
