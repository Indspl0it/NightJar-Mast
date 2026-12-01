package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.nested
import dev.nightjar.mast.core.api.ui.screen
import dev.nightjar.mast.core.api.ui.sheet
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShellDestinationsTest {

    @Test
    fun everyFrozenRouteHasExactlyOneDestination() {
        val destinations = ShellDestinations.build(fullCoverageGraphs())

        val coverage = routeCoverage(destinations)
        assertTrue(coverage.complete, "Coverage: $coverage")
        assertEquals(emptyList(), destinations.problems)
        // One entry per route type: no route appears twice in any list.
        val screenRoutes = destinations.screens.map { it.route }
        val sheetRoutes = destinations.sheets.map { it.route }
        val researchRoutes = destinations.research?.screens?.map { it.route }.orEmpty()
        assertEquals(screenRoutes.size, screenRoutes.toSet().size)
        assertEquals(sheetRoutes.size, sheetRoutes.toSet().size)
        assertEquals(researchRoutes.size, researchRoutes.toSet().size)
        assertEquals(TOP_LEVEL_ROUTE_COUNT, screenRoutes.size + sheetRoutes.size + 1 + coverage.fallbackRoutes.size)
        assertEquals(FALLBACK_ROUTE_COUNT, coverage.fallbackRoutes.size)
        assertEquals(RESEARCH_ROUTE_COUNT, researchRoutes.size)
    }

    @Test
    fun eachGraphRegistersOneTime() {
        val graphs = fullCoverageGraphs().map { it as TestGraph }
        ShellDestinations.build(graphs)
        graphs.forEach { assertEquals(1, it.registerCalls, it.id) }
    }

    @Test
    fun emptySetGivesNoDestinationsAndNoCrash() {
        val destinations = ShellDestinations.build(emptyList())

        assertTrue(destinations.screens.isEmpty())
        assertTrue(destinations.sheets.isEmpty())
        assertNull(destinations.research)
        assertNull(startDestinationFor(destinations))
        val coverage = routeCoverage(destinations)
        assertFalse(coverage.complete)
        assertEquals(TOP_LEVEL_ROUTE_COUNT, coverage.missingRoutes.size)
        assertEquals(RESEARCH_ROUTE_COUNT, coverage.missingResearchRoutes.size)
    }

    @Test
    fun duplicateRouteInSecondGraphRefusesThatWholeGraph() {
        val first = TestGraph("a-status") { screen<Route.Status> { _, _ -> } }
        val second = TestGraph("b-other") {
            screen<Route.Health> { _, _ -> }
            screen<Route.Status> { _, _ -> }
        }

        val destinations = ShellDestinations.build(listOf(second, first))

        assertEquals(listOf("a-status"), destinations.screens.map { it.graphId })
        assertTrue(destinations.hasScreen(Route.Status::class))
        // The refused graph keeps nothing, also the route it declared before the error.
        assertFalse(destinations.hasScreen(Route.Health::class))
        assertEquals(1, destinations.problems.size)
        assertTrue(destinations.problems.single().contains("b-other"))
    }

    @Test
    fun duplicateRouteInsideOneGraphRefusesTheGraph() {
        val graph = TestGraph("status") {
            screen<Route.Status> { _, _ -> }
            screen<Route.Status> { _, _ -> }
        }

        val destinations = ShellDestinations.build(listOf(graph))

        assertTrue(destinations.screens.isEmpty())
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun duplicateSheetIsRefused() {
        val first = TestGraph("a") { sheet<Route.ShieldSheet> { _, _ -> } }
        val second = TestGraph("b") { sheet<Route.ShieldSheet> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(first, second))

        assertEquals(listOf("a"), destinations.sheets.map { it.graphId })
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun sheetRouteDeclaredAsScreenIsRefused() {
        val graph = TestGraph("protect") { screen(Route.LockdownSheet::class) { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(graph))

        assertFalse(destinations.hasSheet(Route.LockdownSheet::class))
        assertTrue(destinations.screens.isEmpty())
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun nestedGraphForAnotherRouteIsRefused() {
        val graph = TestGraph("research") {
            nested<Route.Settings>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.LiveLog> { _, _ -> }
            }
        }

        val destinations = ShellDestinations.build(listOf(graph))

        assertNull(destinations.research)
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun nestedGraphWithoutItsStartDestinationIsRefused() {
        val graph = TestGraph("research") {
            nested<Route.Research>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.Replay> { _, _ -> }
            }
        }

        val destinations = ShellDestinations.build(listOf(graph))

        assertNull(destinations.research)
        assertNull(destinations.researchStart)
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun duplicateResearchRouteInsideTheNestedGraphIsRefused() {
        val graph = TestGraph("research") {
            nested<Route.Research>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.LiveLog> { _, _ -> }
                screen<ResearchRoute.LiveLog> { _, _ -> }
            }
        }

        val destinations = ShellDestinations.build(listOf(graph))

        assertNull(destinations.research)
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun secondNestedGraphIsRefused() {
        val first = TestGraph("a") {
            nested<Route.Research>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.LiveLog> { _, _ -> }
            }
        }
        val second = TestGraph("b") {
            nested<Route.Research>(startDestination = ResearchRoute.Replay) {
                screen<ResearchRoute.Replay> { _, _ -> }
            }
        }

        val destinations = ShellDestinations.build(listOf(second, first))

        assertEquals("a", destinations.research?.graphId)
        assertEquals(ResearchRoute.LiveLog, destinations.researchStart)
        assertTrue(destinations.hasResearchScreen(ResearchRoute.LiveLog::class))
        assertFalse(destinations.hasResearchScreen(ResearchRoute.Replay::class))
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun researchEntryAsScreenClashesWithNestedGraph() {
        val first = TestGraph("a") {
            nested<Route.Research>(startDestination = ResearchRoute.LiveLog) {
                screen<ResearchRoute.LiveLog> { _, _ -> }
            }
        }
        val second = TestGraph("b") { screen<Route.Research> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(first, second))

        assertFalse(destinations.hasScreen(Route.Research::class))
        assertEquals(1, destinations.problems.size)
    }

    @Test
    fun resultDoesNotDependOnSetOrder() {
        val forward = ShellDestinations.build(fullCoverageGraphs())
        val reversed = ShellDestinations.build(fullCoverageGraphs().reversed())

        assertEquals(forward.screens.map { it.routeName }, reversed.screens.map { it.routeName })
        assertEquals(forward.sheets.map { it.routeName }, reversed.sheets.map { it.routeName })
    }

    @Test
    fun clashOwnerIsTheGraphWithTheLowerId() {
        val zeta = TestGraph("zeta") { screen<Route.Status> { _, _ -> } }
        val alpha = TestGraph("alpha") { screen<Route.Status> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(zeta, alpha))

        assertEquals("alpha", destinations.screens.single().graphId)
    }

    @Test
    fun sharedGraphIdIsReportedButBothGraphsRegister() {
        val one = TestGraph("same") { screen<Route.Status> { _, _ -> } }
        val two = TestGraph("same") { screen<Route.Health> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(one, two))

        assertTrue(destinations.hasScreen(Route.Status::class))
        assertTrue(destinations.hasScreen(Route.Health::class))
        assertEquals(1, destinations.problems.size)
        assertTrue(destinations.problems.single().contains("same"))
    }

    @Test
    fun graphThatFailsWithIllegalStateIsRefusedAndOthersStay() {
        val broken = TestGraph("broken") { error("graph setup failed") }
        val good = TestGraph("good") { screen<Route.Status> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(broken, good))

        assertTrue(destinations.hasScreen(Route.Status::class))
        assertEquals(1, destinations.problems.size)
        assertTrue(destinations.problems.single().contains("graph setup failed"))
    }

    @Test
    fun blankAndLongGraphIdsGiveShortReadableMessages() {
        val blank = TestGraph("") { screen<Route.Status> { _, _ -> } }
        val long = TestGraph("x".repeat(500)) { screen<Route.Status> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(blank, long))

        assertEquals(1, destinations.problems.size)
        assertTrue(destinations.problems.single().contains("(no id)"))
        assertTrue(destinations.problems.single().length < 400)
    }

    @Test
    fun sheetForFindsOnlyRegisteredSheets() {
        val graph = TestGraph("protect") { sheet<Route.ShieldSheet> { _, _ -> } }

        val destinations = ShellDestinations.build(listOf(graph))

        assertEquals(Route.ShieldSheet::class, destinations.sheetFor(Route.ShieldSheet("block_2g"))?.route)
        assertNull(destinations.sheetFor(Route.ExportSheet()))
    }
}
