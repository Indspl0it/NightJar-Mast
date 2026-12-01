package dev.nightjar.mast.research.nav

import androidx.compose.runtime.Composable
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.SheetRoute
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureNavigator
import dev.nightjar.mast.core.api.ui.NestedDestinationRegistry
import dev.nightjar.mast.research.home.ResearchAutoOff
import dev.nightjar.mast.research.home.ResearchModeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import java.util.Optional
import kotlin.reflect.KClass

/** Research mode stays off, so the auto-off has nothing to wait for. */
private fun idleAutoOff() = ResearchAutoOff(
    mode = object : ResearchModeStore {
        override val enabled: Flow<Boolean> = flowOf(false)

        override suspend fun setEnabled(on: Boolean) = Unit
    },
    clock = Optional.empty(),
    dispatcher = Dispatchers.Unconfined,
)

class ResearchFeatureGraphTest {
    private class FakeTool(
        override val id: String,
        override val route: ResearchRoute,
        override val order: Int,
        override val group: ResearchToolGroup = ResearchToolGroup.OBSERVE,
    ) : ResearchTool {
        override val titleRes: Int = 0
        override val summaryRes: Int = 0
        override val icon: String = "terminal"

        @Composable
        override fun Content(route: ResearchRoute, navigator: FeatureNavigator) = Unit
    }

    /** Records what a graph registers, like the shell does. */
    private class Recorder : DestinationRegistry {
        var nestedRoute: KClass<*>? = null
        var start: ResearchRoute? = null
        val nestedScreens = mutableListOf<KClass<*>>()

        override fun <T : Route> screen(route: KClass<T>, content: @Composable (T, FeatureNavigator) -> Unit) {
            error("The research graph registers no top-level screen.")
        }

        override fun <T : SheetRoute> sheet(route: KClass<T>, content: @Composable (T, FeatureNavigator) -> Unit) {
            error("The research graph registers no sheet.")
        }

        override fun <T : Route> nested(
            route: KClass<T>,
            startDestination: ResearchRoute,
            builder: NestedDestinationRegistry.() -> Unit,
        ) {
            nestedRoute = route
            start = startDestination
            val registry = object : NestedDestinationRegistry {
                override fun <R : ResearchRoute> screen(
                    route: KClass<R>,
                    content: @Composable (R, FeatureNavigator) -> Unit,
                ) {
                    require(route !in nestedScreens) { "Two destinations for $route." }
                    nestedScreens += route
                }
            }
            registry.builder()
        }
    }

    @Test
    fun theNestedGraphStartsAtTheHomeAndHasADestinationForEachTool() {
        val graph = ResearchFeatureGraph(
            setOf(FakeTool("replay", ResearchRoute.Replay, order = 2), FakeTool("live", ResearchRoute.LiveLog, order = 1)),
            Optional.empty(),
            idleAutoOff(),
        )
        val recorder = Recorder()

        graph.register(recorder)

        assertThat(recorder.nestedRoute).isEqualTo(Route.Research::class)
        assertThat(recorder.start).isEqualTo(ResearchRoute.Home)
        assertThat(recorder.nestedScreens).containsExactly(
            ResearchRoute.Home::class,
            ResearchRoute.LiveLog::class,
            ResearchRoute.Replay::class,
        ).inOrder()
    }

    @Test
    fun toolsAreSortedByGroupThenOrder() {
        val tools = ResearchFeatureGraph.usableTools(
            listOf(
                FakeTool("nv", ResearchRoute.NvExplorer, order = 0, group = ResearchToolGroup.MODEM),
                FakeTool("replay", ResearchRoute.Replay, order = 2),
                FakeTool("live", ResearchRoute.LiveLog, order = 1),
            ),
        )
        assertThat(tools.map { it.id }).containsExactly("live", "replay", "nv").inOrder()
    }

    @Test
    fun aDuplicateToolOrAToolForTheHomeIsLeftOut() {
        val tools = ResearchFeatureGraph.usableTools(
            listOf(
                FakeTool("live", ResearchRoute.LiveLog, order = 1),
                FakeTool("live-copy", ResearchRoute.LiveLog, order = 2),
                FakeTool("live", ResearchRoute.Replay, order = 3),
                FakeTool("home", ResearchRoute.Home, order = 0),
                FakeTool(" ", ResearchRoute.Capture, order = 4),
            ),
        )
        assertThat(tools.map { it.id }).containsExactly("live")
    }

    @Test
    fun aToolWithAnArgumentGetsOneDestinationForItsRouteType() {
        val graph = ResearchFeatureGraph(
            setOf(FakeTool("rule", ResearchRoute.TestRule(analyzerId = null), order = 1)),
            Optional.empty(),
            idleAutoOff(),
        )
        val recorder = Recorder()
        graph.register(recorder)
        assertThat(recorder.nestedScreens).contains(ResearchRoute.TestRule::class)
    }
}
