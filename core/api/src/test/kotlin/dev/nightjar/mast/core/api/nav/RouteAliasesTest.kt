@file:Suppress("DEPRECATION")

package dev.nightjar.mast.core.api.nav

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** An old route maps to the route that now shows the same thing, and every other route maps to itself. */
class RouteAliasesTest {

    private val cellKey = "lte:001-01:1:256"

    @Test
    fun towerMapsToCell() {
        assertThat(Route.Tower(cellKey).canonical()).isEqualTo(Route.Cell(cellKey))
    }

    @Test
    fun radioMapsToSim() {
        assertThat(Route.Radio(simSlot = 1).canonical()).isEqualTo(Route.Sim(simSlot = 1))
    }

    @Test
    fun healthMapsToMonitoring() {
        assertThat(Route.Health.canonical()).isEqualTo(Route.Monitoring)
    }

    @Test
    fun evidenceMapsToIncident() {
        assertThat(Route.Evidence(incidentId = 7L).canonical()).isEqualTo(Route.Incident(incidentId = 7L))
    }

    @Test
    fun weekMapsToTheSevenDayTimelineThatEndsSixDaysAfterTheStart() {
        assertThat(Route.Week(weekStart = "2026-11-16").canonical())
            .isEqualTo(Route.Timeline(day = "2026-11-22", range = RouteRanges.WEEK))
        assertThat(Route.Week(weekStart = "2026-12-28").canonical())
            .isEqualTo(Route.Timeline(day = "2027-01-03", range = RouteRanges.WEEK))
    }

    @Test
    fun theCurrentWeekMapsToTheSevenDayTimelineOfToday() {
        assertThat(Route.Week().canonical()).isEqualTo(Route.Timeline(day = null, range = RouteRanges.WEEK))
    }

    @Test
    fun aWeekWithABadStartDoesNotThrow() {
        assertThat(Route.Week(weekStart = "not a day").canonical())
            .isEqualTo(Route.Timeline(day = null, range = RouteRanges.WEEK))
    }

    @Test
    fun aTowerWithABadCellKeyMapsToTheMapInsteadOfThrowing() {
        assertThat(Route.Tower("").canonical()).isEqualTo(Route.Map())
        assertThat(Route.Tower("not a cell").canonical()).isEqualTo(Route.Map())
    }

    @Test
    fun anEvidenceWithABadIncidentMapsToTheTimelineInsteadOfThrowing() {
        assertThat(Route.Evidence(incidentId = 0L).canonical()).isEqualTo(Route.Timeline())
    }

    @Test
    fun everyOtherRouteMapsToItself() {
        listOf(
            Route.Welcome, Route.DeviceCheck, Route.ChooseLevel, Route.Status, Route.Timeline(), Route.Map(),
            Route.Protect, Route.Incident(1L), Route.Cell(cellKey), Route.Sim(0), Route.Monitoring, Route.Settings,
            Route.Notifications, Route.Research, Route.Rules(Route.Rules.SECTION_PLACES),
            Route.Rules(Route.Rules.SECTION_MODEM), Route.Check("modem"), Route.ChangeLog, Route.Guide(),
            Route.ShieldSheet("block_2g"), Route.LockdownSheet(), Route.ExportSheet(), Route.RestoreSheet,
            Route.MuteSheet("modem"), Route.PlaceSheet(0.0, 0.0),
        ).forEach { assertThat(it.canonical()).isEqualTo(it) }
    }

    @Test
    fun theCanonicalRouteIsNeverAnOldRoute() {
        val old = listOf(
            Route.Tower(cellKey), Route.Tower(""), Route.Radio(0), Route.Health, Route.Evidence(3L),
            Route.Evidence(0L), Route.Week(), Route.Week("2026-11-16"), Route.Week("bad"),
        )
        old.forEach { route ->
            val target = route.canonical()
            assertThat(target.canonical()).isEqualTo(target)
            assertThat(target).isNotInstanceOf(Route.Tower::class.java)
            assertThat(target).isNotInstanceOf(Route.Radio::class.java)
            assertThat(target).isNotInstanceOf(Route.Evidence::class.java)
            assertThat(target).isNotInstanceOf(Route.Week::class.java)
            assertThat(target).isNotEqualTo(Route.Health)
        }
    }

    @Test
    fun isLegacyIsTrueOnlyForOldRoutes() {
        listOf(Route.Tower(cellKey), Route.Radio(0), Route.Health, Route.Evidence(3L), Route.Week())
            .forEach { assertThat(it.isLegacy).isTrue() }
        listOf(Route.Cell(cellKey), Route.Sim(0), Route.Monitoring, Route.Incident(3L), Route.Timeline(), Route.Status)
            .forEach { assertThat(it.isLegacy).isFalse() }
    }
}
