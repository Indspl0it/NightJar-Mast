package dev.nightjar.mast.app.nav

import androidx.compose.runtime.Composable
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.NestedDestinationRegistry
import kotlin.reflect.KClass

/**
 * Every destination that the feature graphs declare, collected once per process.
 *
 * [build] calls [FeatureGraph.register] for each graph in a stable order (graph ID, then class
 * name), so the result does not depend on the order of the Hilt set. A graph is all or nothing:
 * when its registration fails (a route that already has a destination, a sheet route declared as
 * a screen, a nested graph with a missing start destination), the shell drops every destination
 * of that graph, keeps the destinations of the other graphs and records the reason in
 * [problems]. The first graph that claims a route keeps it. The shell never crashes on a bad
 * graph, and a route without a destination is simply not reachable.
 */
public class ShellDestinations private constructor(
    internal val screens: List<ScreenEntry<out Route>>,
    internal val sheets: List<SheetEntry<out SheetRoute>>,
    internal val research: ResearchGraphEntry?,
    /** Developer messages about graphs that the shell refused or that share an ID. Not user text. */
    internal val problems: List<String>,
) {
    private val screenByRoute: Map<KClass<out Route>, ScreenEntry<out Route>> = screens.associateBy { it.route }
    private val sheetByRoute: Map<KClass<out SheetRoute>, SheetEntry<out SheetRoute>> =
        sheets.associateBy { it.route }
    private val researchByRoute: Map<KClass<out ResearchRoute>, ScreenEntry<out ResearchRoute>> =
        research?.screens?.associateBy { it.route }.orEmpty()

    /** True when [route] has a full-screen destination outside the nested research graph. */
    internal fun hasScreen(route: KClass<out Route>): Boolean = route in screenByRoute

    /** True when [route] has a sheet destination. */
    internal fun hasSheet(route: KClass<out SheetRoute>): Boolean = route in sheetByRoute

    /** The sheet destination for [sheet], or null when no graph declares one. */
    internal fun sheetFor(sheet: SheetRoute): SheetEntry<out SheetRoute>? = sheetByRoute[sheet::class]

    /** The first destination of the nested research graph, or null when no graph declares it. */
    internal val researchStart: ResearchRoute?
        get() = research?.startDestination

    /** True when [route] has a destination inside the nested research graph. */
    internal fun hasResearchScreen(route: KClass<out ResearchRoute>): Boolean = route in researchByRoute

    /** Qualified names of every route type with a destination, the research entry included. */
    internal val registeredRouteNames: Set<String>
        get() = buildSet {
            screens.forEach { add(it.routeName) }
            sheets.forEach { add(it.routeName) }
            if (research != null) add(Route.Research::class.nameForMessages())
        }

    /** Qualified names of every research route type with a destination. */
    internal val registeredResearchRouteNames: Set<String>
        get() = research?.screens?.mapTo(HashSet()) { it.routeName }.orEmpty()

    internal companion object {
        /** Collects the destinations of [graphs]. Never throws for a bad graph. */
        fun build(graphs: Collection<FeatureGraph>): ShellDestinations {
            val ordered = graphs.sortedWith(compareBy<FeatureGraph>({ it.id }, { it.javaClass.name }))
            val claimed = HashMap<KClass<*>, String>()
            val screens = ArrayList<ScreenEntry<out Route>>()
            val sheets = ArrayList<SheetEntry<out SheetRoute>>()
            var research: ResearchGraphEntry? = null
            val problems = ArrayList<String>()

            ordered.groupBy { it.id }.filterValues { it.size > 1 }.keys.forEach { id ->
                problems += "More than one feature graph uses the ID '${id.forMessages()}'."
            }

            for (graph in ordered) {
                val registration = GraphRegistration(graph.id.forMessages(), claimed)
                val failure = try {
                    graph.register(registration)
                    null
                } catch (e: IllegalArgumentException) {
                    e
                } catch (e: IllegalStateException) {
                    e
                }
                if (failure != null) {
                    val reason = failure.message ?: failure.javaClass.name
                    problems += "Feature graph '${graph.id.forMessages()}' was refused: $reason"
                    continue
                }
                registration.commitInto(claimed)
                screens += registration.screens
                sheets += registration.sheets
                registration.research?.let { research = it }
            }
            return ShellDestinations(screens, sheets, research, problems)
        }
    }
}

/** A full-screen destination for the route type [route]. */
internal class ScreenEntry<T : Any>(
    val route: KClass<T>,
    val graphId: String,
    private val content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    val routeName: String get() = route.nameForMessages()

    /** Adds this destination to the navigation graph that [builder] builds. */
    fun addTo(builder: NavGraphBuilder, navigator: FeatureNavigator) {
        builder.composable(route = route) { backStackEntry ->
            DecodedDestination(backStackEntry, route, navigator, content)
        }
    }
}

/** A sheet destination for the sheet route type [route]. */
internal class SheetEntry<T : SheetRoute>(
    val route: KClass<T>,
    val graphId: String,
    private val content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
) {
    val routeName: String get() = route.nameForMessages()

    /**
     * Shows the sheet for [sheet]. Draws nothing when [sheet] is not of type [route]. The sheet
     * content draws its own kit sheet scaffold, which supplies the scrim and the pane title.
     */
    @Composable
    fun Render(sheet: SheetRoute, navigator: FeatureNavigator) {
        val typed = if (route.java.isInstance(sheet)) route.java.cast(sheet) else null
        content(typed ?: return, navigator)
    }
}

/** The nested research graph: its first destination and the destinations inside it. */
internal class ResearchGraphEntry(
    val graphId: String,
    val startDestination: ResearchRoute,
    val screens: List<ScreenEntry<out ResearchRoute>>,
)

/**
 * The registry that one graph sees. It checks every claim against [claimed] (the routes of the
 * graphs already accepted) and against its own claims. The caller copies the claims into
 * [claimed] only when the whole graph registered without an error.
 */
private class GraphRegistration(
    private val graphId: String,
    private val claimed: Map<KClass<*>, String>,
) : DestinationRegistry {
    private val own = LinkedHashMap<KClass<*>, String>()
    val screens = ArrayList<ScreenEntry<out Route>>()
    val sheets = ArrayList<SheetEntry<out SheetRoute>>()
    var research: ResearchGraphEntry? = null
        private set

    override fun <T : Route> screen(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    ) {
        require(!SheetRoute::class.java.isAssignableFrom(route.java)) {
            "${route.nameForMessages()} is a sheet route. Declare it with sheet()."
        }
        claim(route)
        screens += ScreenEntry(route, graphId, content)
    }

    override fun <T : SheetRoute> sheet(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    ) {
        claim(route)
        sheets += SheetEntry(route, graphId, content)
    }

    override fun <T : Route> nested(
        route: KClass<T>,
        startDestination: ResearchRoute,
        builder: NestedDestinationRegistry.() -> Unit,
    ) {
        require(route == Route.Research::class) {
            "Only ${Route.Research::class.nameForMessages()} can be a nested graph, " +
                "not ${route.nameForMessages()}."
        }
        claim(route)
        val nested = NestedRegistration(graphId)
        nested.builder()
        require(nested.has(startDestination::class)) {
            "The nested graph has no destination for its start ${startDestination::class.nameForMessages()}."
        }
        research = ResearchGraphEntry(graphId, startDestination, nested.screens.toList())
    }

    fun commitInto(target: MutableMap<KClass<*>, String>) {
        target.putAll(own)
    }

    private fun claim(route: KClass<*>) {
        val owner = claimed[route] ?: own[route]
        require(owner == null) {
            "${route.nameForMessages()} already has a destination in graph '$owner'."
        }
        own[route] = graphId
    }
}

/** The registry inside the nested research graph. Each research route type has one destination. */
private class NestedRegistration(private val graphId: String) : NestedDestinationRegistry {
    private val own = HashSet<KClass<*>>()
    val screens = ArrayList<ScreenEntry<out ResearchRoute>>()

    override fun <T : ResearchRoute> screen(
        route: KClass<T>,
        content: @Composable (route: T, navigator: FeatureNavigator) -> Unit,
    ) {
        require(own.add(route)) { "${route.nameForMessages()} already has a destination in the nested graph." }
        screens += ScreenEntry(route, graphId, content)
    }

    fun has(route: KClass<*>): Boolean = route in own
}

/** The qualified name of this class, or its Java name when Kotlin has none (local classes). */
internal fun KClass<*>.nameForMessages(): String = qualifiedName ?: java.name

/** Graph IDs come from feature code. Keep messages short and readable. */
private fun String.forMessages(): String = when {
    isBlank() -> "(no id)"
    length > MAX_ID_IN_MESSAGE -> take(MAX_ID_IN_MESSAGE) + "..."
    else -> this
}

private const val MAX_ID_IN_MESSAGE = 64
