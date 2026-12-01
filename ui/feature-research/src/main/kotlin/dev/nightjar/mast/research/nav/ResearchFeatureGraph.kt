package dev.nightjar.mast.research.nav

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dagger.multibindings.Multibinds
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.NestedDestinationRegistry
import dev.nightjar.mast.core.api.ui.nested
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.research.home.ResearchAutoOff
import dev.nightjar.mast.ui.design.component.kit.NjEmptyLine
import dev.nightjar.mast.ui.design.component.kit.NjGroupedList
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.component.kit.NjRowLead
import dev.nightjar.mast.ui.design.component.kit.NjTopBar
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import dev.nightjar.mast.ui.research.R
import java.util.Optional
import javax.inject.Inject
import kotlin.reflect.KClass

/**
 * The Research nested graph for [Route.Research].
 *
 * The start is the Research home. Each tool gets a destination for its route type. Back from a
 * tool returns to the home. When the user opens a screen outside Research, the shell removes the
 * whole nested graph from the back stack, so the next visit starts at the home again.
 *
 * Every touch inside the graph is a Research interaction. It moves the deadline at which
 * [ResearchAutoOff] turns research mode off.
 */
class ResearchFeatureGraph @Inject constructor(
    tools: Set<@JvmSuppressWildcards ResearchTool>,
    private val home: Optional<ResearchHome>,
    private val autoOff: ResearchAutoOff,
) : FeatureGraph {
    override val id: String = ID

    /** The usable tools, sorted by group then order. See [usableTools]. */
    val tools: List<ResearchTool> = usableTools(tools)

    override fun register(registry: DestinationRegistry) {
        // Research mode that is already on at app start gets its deadline now.
        autoOff.start()
        registry.nested<Route.Research>(startDestination = START) {
            screen<ResearchRoute.Home> { _, navigator ->
                InteractionWatch(autoOff) { HomeOrList(navigator) }
            }
            tools.forEach { tool -> toolScreen(tool, autoOff) }
        }
    }

    @Composable
    private fun HomeOrList(navigator: FeatureNavigator) {
        if (home.isPresent) {
            home.get().Content(tools, navigator)
        } else {
            ToolList(tools, navigator)
        }
    }

    companion object {
        const val ID: String = "research"

        /** The start of the nested graph: the Research home. */
        val START: ResearchRoute = ResearchRoute.Home

        private const val TAG = "NightJarResearch"

        /**
         * Sorts [tools] by group, then order, then ID. Drops a tool whose ID or route type an
         * earlier tool uses, and a tool for the home route, so that a bad contribution can never
         * stop the graph from loading.
         */
        fun usableTools(tools: Collection<ResearchTool>): List<ResearchTool> {
            val sorted = tools.sortedWith(compareBy({ it.group }, { it.order }, { it.id }))
            val ids = HashSet<String>()
            val routes = HashSet<KClass<*>>()
            return sorted.filter { tool ->
                val routeType = tool.route::class
                val usable = tool.id.isNotBlank() &&
                    routeType != START::class &&
                    ids.add(tool.id) &&
                    routes.add(routeType)
                if (!usable) logDropped(tool)
                usable
            }
        }

        private fun logDropped(tool: ResearchTool) {
            runCatching { NjLog.w(TAG, "Research tool '${tool.id}' is left out: its ID or route is already used.") }
        }
    }
}

@Suppress("UNCHECKED_CAST")
private fun NestedDestinationRegistry.toolScreen(tool: ResearchTool, autoOff: ResearchAutoOff) {
    val type = tool.route::class as KClass<ResearchRoute>
    screen(type) { route, navigator -> InteractionWatch(autoOff) { tool.Content(route, navigator) } }
}

/**
 * Shows [content] and tells [autoOff] about each press and release inside it. The watcher looks at
 * the touch in the initial pass and consumes nothing, so the screen below works as before. Moves
 * and scrolls do not count by themselves: a scroll starts with a press, and each frame of a drag
 * would only add work.
 */
@Composable
private fun InteractionWatch(autoOff: ResearchAutoOff, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier.fillMaxSize().pointerInput(autoOff) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press || event.type == PointerEventType.Release) {
                        autoOff.touch()
                    }
                }
            }
        },
    ) {
        content()
    }
}

/** The plain tool list when no Research home is in the build. */
@Composable
private fun ToolList(tools: List<ResearchTool>, navigator: FeatureNavigator) {
    Column(modifier = Modifier.fillMaxSize().background(NjMastTheme.colors.bg)) {
        NjTopBar(title = stringResource(R.string.research_nav_title), onBack = navigator::back)
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = NjMastTheme.spacing.screenSide),
        ) {
            if (tools.isEmpty()) {
                NjEmptyLine(stringResource(R.string.research_nav_no_tools))
            } else {
                NjGroupedList(items = tools) { tool ->
                    NjRow(
                        title = stringResource(tool.titleRes),
                        sub = stringResource(tool.summaryRes),
                        lead = { NjRowLead(icon = tool.icon) },
                        showChevron = true,
                        onClick = { navigator.navigate(tool.route) },
                    )
                }
            }
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
internal abstract class ResearchGraphModule {
    @Binds
    @IntoSet
    abstract fun graph(graph: ResearchFeatureGraph): FeatureGraph

    @Multibinds
    abstract fun tools(): Set<ResearchTool>

    @BindsOptionalOf
    abstract fun home(): ResearchHome
}
