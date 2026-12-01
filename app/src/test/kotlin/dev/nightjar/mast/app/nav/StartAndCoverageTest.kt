package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.screen
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.serializer
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartAndCoverageTest {

    @Test
    fun startIsStatusWhenItHasADestination() {
        assertEquals(Route.Status, startDestinationFor(ShellDestinations.build(fullCoverageGraphs())))
    }

    @Test
    fun startFallsBackInOrderWhenStatusIsMissing() {
        val noStatus = TestGraph("other") {
            screen<Route.Settings> { _, _ -> }
            screen<Route.Protect> { _, _ -> }
        }

        assertEquals(Route.Protect, startDestinationFor(ShellDestinations.build(listOf(noStatus))))
    }

    @Test
    fun routesThatNeedAnArgumentAreNeverTheStart() {
        val onlyIncident = TestGraph("incident") { screen<Route.Incident> { _, _ -> } }

        assertNull(startDestinationFor(ShellDestinations.build(listOf(onlyIncident))))
    }

    @Test
    fun routeListsComeFromTheFrozenModel() {
        val routes = sealedSubtypeNames(serializer<Route>().descriptor)
        val research = sealedSubtypeNames(serializer<ResearchRoute>().descriptor)

        assertEquals(TOP_LEVEL_ROUTE_COUNT, routes?.size)
        assertEquals(RESEARCH_ROUTE_COUNT, research?.size)
        assertTrue(routes.orEmpty().contains(Route.ShieldSheet::class.qualifiedName))
        assertTrue(routes.orEmpty().contains(Route.Research::class.qualifiedName))
        assertTrue(research.orEmpty().contains(ResearchRoute.Capture::class.qualifiedName))
    }

    @Test
    fun nonSealedDescriptorGivesNoList() {
        assertNull(sealedSubtypeNames(String.serializer().descriptor))
        assertNull(sealedSubtypeNames(serializer<Route.Status>().descriptor))
    }

    @Test
    fun coverageNamesEveryMissingRoute() {
        val partial = ShellDestinations.build(listOf(TestGraph("status") { screen<Route.Status> { _, _ -> } }))

        val coverage = routeCoverage(partial)

        assertTrue(coverage.routeListReadable)
        assertFalse(coverage.complete)
        // Status has a screen, and the check route falls back to Status: neither is missing.
        assertEquals(TOP_LEVEL_ROUTE_COUNT - 2, coverage.missingRoutes.size)
        assertFalse(coverage.missingRoutes.contains(Route.Status::class.qualifiedName))
        assertEquals(listOf(Route.Check::class.qualifiedName), coverage.fallbackRoutes)
        assertEquals(RESEARCH_ROUTE_COUNT, coverage.missingResearchRoutes.size)
    }

    @Test
    fun newRoutesAreCoveredThroughTheirFallbackScreens() {
        val coverage = routeCoverage(ShellDestinations.build(fullCoverageGraphs()))

        assertTrue(coverage.complete, "Coverage: $coverage")
        assertEquals(
            listOf(
                Route.Cell::class,
                Route.ChangeLog::class,
                Route.Check::class,
                Route.Guide::class,
                Route.Monitoring::class,
                Route.MuteSheet::class,
                Route.PlaceSheet::class,
                Route.RestoreSheet::class,
                Route.Sim::class,
            ).map { it.qualifiedName }.sortedBy { it },
            coverage.fallbackRoutes,
        )
    }

    @Test
    fun unreadableRouteListIsNeverComplete() {
        val unknown = RouteCoverage(
            routeListReadable = false,
            missingRoutes = emptyList(),
            missingResearchRoutes = emptyList(),
        )

        assertFalse(unknown.complete)
    }
}
