package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteFallbackTest {

    private val cell = "lte:001-01:1:256"

    /** One route of each type that has a fallback. */
    private val samples: List<Route> = listOf(
        Route.Week("2026-11-16"),
        Route.Evidence(3),
        Route.Tower(cell),
        Route.Radio(1),
        Route.Health,
        Route.Cell(cell),
        Route.Sim(1),
        Route.Monitoring,
        Route.Check(CheckKind.MODEM),
        Route.ChangeLog,
        Route.Guide(),
        Route.RestoreSheet,
        Route.MuteSheet(CheckKind.SIM),
        Route.PlaceSheet(1.5, 2.5),
    )

    @Test
    fun theTypeTableAgreesWithTheRouteFunction() {
        assertEquals(RouteFallback.targets.keys, samples.map { it::class }.toSet())
        for (route in samples) {
            val next = RouteFallback.of(route)
            assertEquals(RouteFallback.targets[route::class], next?.let { it::class }, "route $route")
        }
    }

    @Test
    fun routesWithoutAFallbackGiveNull() {
        listOf(Route.Status, Route.Protect, Route.Settings, Route.Incident(1), Route.Timeline(), Route.Map())
            .forEach { assertNull(RouteFallback.of(it), "route $it") }
    }

    @Test
    fun towerWithABadKeyFallsBackToTheMap() {
        assertEquals(Route.Map(), RouteFallback.of(Route.Tower("not a cell key")))
    }

    @Test
    fun resolveReturnsTheRouteItselfWhenItHasADestination() {
        assertEquals(Route.Cell(cell), RouteFallback.resolve(Route.Cell(cell)) { true })
    }

    @Test
    fun resolveStopsOnALoop() {
        var asked = 0
        val result = RouteFallback.resolve(Route.Cell(cell)) {
            asked++
            false
        }

        assertNull(result)
        // Cell, then Tower; the chain then comes back to Cell and stops.
        assertEquals(2, asked)
    }

    @Test
    fun resolveFollowsTheChainToTheFirstDestination() {
        val result = RouteFallback.resolve(Route.PlaceSheet(1.0, 2.0)) { it is Route.Rules }

        assertEquals(Route.Rules(Route.Rules.SECTION_PLACES), result)
    }

    @Test
    fun typeCoverageFollowsTheTableAndStopsOnALoop() {
        val tower = Route.Tower::class.qualifiedName.orEmpty()
        val cellName = Route.Cell::class.qualifiedName.orEmpty()

        assertTrue(RouteFallback.reachesByType(cellName, setOf(tower)))
        assertFalse(RouteFallback.reachesByType(cellName, emptySet()))
        assertFalse(RouteFallback.reachesByType(Route.Status::class.qualifiedName.orEmpty(), setOf(tower)))
    }
}
