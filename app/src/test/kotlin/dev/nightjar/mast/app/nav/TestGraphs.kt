package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.DestinationRegistry
import dev.nightjar.mast.core.api.ui.FeatureGraph
import dev.nightjar.mast.core.api.ui.nested
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.core.api.ui.sheet

/** A feature graph for tests. [block] declares its destinations. */
internal class TestGraph(
    override val id: String,
    private val block: DestinationRegistry.() -> Unit,
) : FeatureGraph {
    var registerCalls: Int = 0
        private set

    override fun register(registry: DestinationRegistry) {
        registerCalls++
        registry.block()
    }
}

/**
 * Graphs that together declare one destination for every frozen route, split by feature module
 * as the real app does. The content of each destination is empty.
 */
internal fun fullCoverageGraphs(): List<FeatureGraph> = listOf(
    TestGraph("onboarding") {
        screen<Route.Welcome> { _, _ -> }
        screen<Route.DeviceCheck> { _, _ -> }
        screen<Route.ChooseLevel> { _, _ -> }
    },
    TestGraph("status") {
        screen<Route.Status> { _, _ -> }
        screen<Route.Radio> { _, _ -> }
    },
    TestGraph("timeline") {
        screen<Route.Timeline> { _, _ -> }
        screen<Route.Week> { _, _ -> }
    },
    TestGraph("incident") {
        screen<Route.Incident> { _, _ -> }
        screen<Route.Evidence> { _, _ -> }
        sheet<Route.ExportSheet> { _, _ -> }
    },
    TestGraph("map") {
        screen<Route.Map> { _, _ -> }
        screen<Route.Tower> { _, _ -> }
    },
    TestGraph("protect") {
        screen<Route.Protect> { _, _ -> }
        screen<Route.Rules> { _, _ -> }
        sheet<Route.ShieldSheet> { _, _ -> }
        sheet<Route.LockdownSheet> { _, _ -> }
    },
    TestGraph("health") {
        screen<Route.Health> { _, _ -> }
    },
    TestGraph("settings") {
        screen<Route.Settings> { _, _ -> }
        screen<Route.Notifications> { _, _ -> }
    },
    TestGraph("research") {
        nested<Route.Research>(startDestination = ResearchRoute.Home) {
            screen<ResearchRoute.Home> { _, _ -> }
            screen<ResearchRoute.LiveLog> { _, _ -> }
            screen<ResearchRoute.Replay> { _, _ -> }
            screen<ResearchRoute.TestRule> { _, _ -> }
            screen<ResearchRoute.ProbeWizard> { _, _ -> }
            screen<ResearchRoute.LogMasks> { _, _ -> }
            screen<ResearchRoute.NvExplorer> { _, _ -> }
            screen<ResearchRoute.QmiConsole> { _, _ -> }
            screen<ResearchRoute.CorpusImport> { _, _ -> }
            screen<ResearchRoute.Capture> { _, _ -> }
            screen<ResearchRoute.CellBandLock> { _, _ -> }
        }
    },
)

/** The frozen route model has 29 top-level routes and 10 research routes (Home and nine tools). */
internal const val TOP_LEVEL_ROUTE_COUNT: Int = 29
internal const val RESEARCH_ROUTE_COUNT: Int = 11

/**
 * The routes of the redesign that have no screen of their own yet in [fullCoverageGraphs]: cell,
 * SIM, check, change log, guide, monitoring, and the restore, mute and place sheets. Each one opens
 * a fallback screen.
 */
internal const val FALLBACK_ROUTE_COUNT: Int = 9
