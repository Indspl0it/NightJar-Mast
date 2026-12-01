package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.ResearchRoute
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.ui.screen
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NavPlannerTest {

    private val all = ShellDestinations.build(fullCoverageGraphs())
    private val statusOnly = ShellDestinations.build(listOf(TestGraph("status") { screen<Route.Status> { _, _ -> } }))

    private val home = NavSnapshot(sheetOpen = false, inResearch = false, canPop = false)
    private val deeper = home.copy(canPop = true)
    private val withSheet = deeper.copy(sheetOpen = true)
    private val inResearch = deeper.copy(inResearch = true)

    @Test
    fun screenRouteOpensAsScreen() {
        val command = NavPlanner.open(Route.Incident(7), all, home)

        assertEquals(NavCommand.ShowScreen(Route.Incident(7), closeSheet = false, leaveResearch = false), command)
    }

    @Test
    fun everySheetRouteOpensAsSheetAndNeverAsScreen() {
        val sheets = listOf(Route.ShieldSheet("block_2g", 1), Route.LockdownSheet(), Route.ExportSheet(3))
        for (sheet in sheets) {
            for (state in listOf(home, deeper, withSheet, inResearch)) {
                assertEquals(NavCommand.ShowSheet(sheet), NavPlanner.open(sheet, all, state))
            }
        }
    }

    @Test
    fun sheetOverSheetReplacesTheOpenSheet() {
        val command = NavPlanner.open(Route.ExportSheet(), all, withSheet)

        assertEquals(NavCommand.ShowSheet(Route.ExportSheet()), command)
    }

    @Test
    fun openingAScreenFromASheetClosesTheSheet() {
        val command = NavPlanner.open(Route.Settings, all, withSheet)

        assertEquals(NavCommand.ShowScreen(Route.Settings, closeSheet = true, leaveResearch = false), command)
    }

    @Test
    fun unknownScreenRouteIsIgnored() {
        assertIs<NavCommand.Ignore>(NavPlanner.open(Route.Health, statusOnly, home))
    }

    @Test
    fun newRouteWithoutItsScreenOpensTheClosestExistingScreen() {
        val cell = "lte:001-01:1:256"
        val expected = mapOf(
            Route.Cell(cell) to Route.Tower(cell),
            Route.Sim(1) to Route.Radio(1),
            Route.Monitoring to Route.Health,
            Route.Check("modem") to Route.Status,
            Route.ChangeLog to Route.Protect,
            Route.Guide() to Route.Settings,
            Route.RestoreSheet to Route.Protect,
            Route.MuteSheet("sim") to Route.Notifications,
            Route.PlaceSheet(1.5, 2.5) to Route.Rules(Route.Rules.SECTION_PLACES),
        )
        for ((route, screen) in expected) {
            assertEquals(
                NavCommand.ShowScreen(screen, closeSheet = false, leaveResearch = false),
                NavPlanner.open(route, all, home),
                "route $route",
            )
        }
    }

    @Test
    fun oldRouteWithoutItsScreenOpensItsNewScreen() {
        val newOnly = ShellDestinations.build(
            listOf(
                TestGraph("new") {
                    screen<Route.Status> { _, _ -> }
                    screen<Route.Monitoring> { _, _ -> }
                    screen<Route.Cell> { _, _ -> }
                },
            ),
        )
        val cell = "lte:001-01:1:256"

        assertEquals(
            NavCommand.ShowScreen(Route.Monitoring, closeSheet = false, leaveResearch = false),
            NavPlanner.open(Route.Health, newOnly, home),
        )
        assertEquals(
            NavCommand.ShowScreen(Route.Cell(cell), closeSheet = false, leaveResearch = false),
            NavPlanner.open(Route.Tower(cell), newOnly, home),
        )
    }

    @Test
    fun routeWithItsOwnScreenNeverFallsBack() {
        val cell = "lte:001-01:1:256"
        assertEquals(
            NavCommand.ShowScreen(Route.Tower(cell), closeSheet = false, leaveResearch = false),
            NavPlanner.open(Route.Tower(cell), all, home),
        )
    }

    @Test
    fun fallbackLoopWithoutAnyScreenIsIgnored() {
        // Cell falls back to Tower and Tower to Cell; neither has a screen here.
        assertIs<NavCommand.Ignore>(NavPlanner.open(Route.Cell("lte:001-01:1:256"), statusOnly, home))
    }

    @Test
    fun unknownSheetRouteIsIgnored() {
        assertIs<NavCommand.Ignore>(NavPlanner.open(Route.LockdownSheet(), statusOnly, home))
    }

    @Test
    fun researchEntryOpensTheNestedGraph() {
        val command = NavPlanner.open(Route.Research, all, deeper)

        assertEquals(NavCommand.EnterResearch(then = null, closeSheet = false), command)
    }

    @Test
    fun researchEntryFromASheetClosesTheSheet() {
        val command = NavPlanner.open(Route.Research, all, withSheet)

        assertEquals(NavCommand.EnterResearch(then = null, closeSheet = true), command)
    }

    @Test
    fun researchEntryInsideResearchIsIgnored() {
        assertIs<NavCommand.Ignore>(NavPlanner.open(Route.Research, all, inResearch))
        assertEquals(NavCommand.CloseSheet, NavPlanner.open(Route.Research, all, inResearch.copy(sheetOpen = true)))
    }

    @Test
    fun researchEntryWithoutNestedGraphIsIgnored() {
        assertIs<NavCommand.Ignore>(NavPlanner.open(Route.Research, statusOnly, home))
    }

    @Test
    fun researchRouteFromOutsideOpensTheGraphFirst() {
        val command = NavPlanner.open(ResearchRoute.Replay, all, deeper)

        assertEquals(NavCommand.EnterResearch(then = ResearchRoute.Replay, closeSheet = false), command)
    }

    @Test
    fun researchStartFromOutsideOpensOnlyTheGraph() {
        // The research graph starts at Home (the test graphs use the start of the feature graph).
        val command = NavPlanner.open(ResearchRoute.Home, all, deeper)

        assertEquals(NavCommand.EnterResearch(then = null, closeSheet = false), command)
    }

    @Test
    fun researchRouteInsideResearchOpensDirectly() {
        val command = NavPlanner.open(ResearchRoute.TestRule("network_downgrade"), all, inResearch)

        assertEquals(
            NavCommand.ShowResearchScreen(ResearchRoute.TestRule("network_downgrade"), closeSheet = false),
            command,
        )
    }

    @Test
    fun researchRouteWithoutDestinationIsIgnored() {
        assertIs<NavCommand.Ignore>(NavPlanner.open(ResearchRoute.Capture, statusOnly, inResearch))
    }

    @Test
    fun leavingResearchForAnotherScreenClearsTheNestedGraph() {
        val command = NavPlanner.open(Route.Status, all, inResearch)

        assertEquals(NavCommand.ShowScreen(Route.Status, closeSheet = false, leaveResearch = true), command)
    }

    @Test
    fun sheetInsideResearchKeepsResearchOpen() {
        val command = NavPlanner.open(Route.LockdownSheet(), all, inResearch)

        assertEquals(NavCommand.ShowSheet(Route.LockdownSheet()), command)
    }

    @Test
    fun backClosesTheSheetFirst() {
        assertEquals(NavCommand.CloseSheet, NavPlanner.back(withSheet))
        assertEquals(NavCommand.CloseSheet, NavPlanner.back(withSheet.copy(canPop = false)))
    }

    @Test
    fun backPopsWhenADestinationIsBelow() {
        assertEquals(NavCommand.PopBack, NavPlanner.back(deeper))
    }

    @Test
    fun backOnTheFirstDestinationLeavesTheApp() {
        assertEquals(NavCommand.Exit, NavPlanner.back(home))
    }
}
