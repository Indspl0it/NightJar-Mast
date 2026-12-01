package dev.nightjar.mast.app.deeplink

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nightjar.mast.core.api.nav.Route
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Every live row of the entry table, the app lock rule and stale incidents. */
@RunWith(AndroidJUnit4::class)
class DeepLinkRouterTest {
    private val normal = DeepLinkContext(appLockOn = false, incidentStored = { true })
    private val cellKey = "lte:001-01:1:256"

    private fun plan(entry: DeepLinkEntry, context: DeepLinkContext = normal) = DeepLinkRouter.plan(entry, context)

    @Test
    fun incidentEntriesOpenTheIncidentOverStatus() {
        for (entry in listOf(DeepLinkEntry.Incident(42), DeepLinkEntries.fromLink("nightjar-mast://incident/42"))) {
            val plan = plan(requireNotNull(entry))
            assertEquals(listOf(Route.Status, Route.Incident(42)), plan.backStack)
            assertNull(plan.sheet)
        }
    }

    @Test
    fun theLockDownActionOpensTheSheetOverTheIncident() {
        val plan = plan(DeepLinkEntry.LockdownAction(42, sim = 1))

        assertEquals(listOf(Route.Status, Route.Incident(42)), plan.backStack)
        assertEquals(Route.LockdownSheet(1), plan.sheet)
        assertFalse(plan.unlockFirst)
    }

    @Test
    fun theExportActionOpensTheExportSheetOverTheIncident() {
        val plan = plan(DeepLinkEntry.Link(Route.ExportSheet(42)))

        assertEquals(listOf(Route.Status, Route.Incident(42)), plan.backStack)
        assertEquals(Route.ExportSheet(42), plan.sheet)
    }

    @Test
    fun theExportActionOfADeletedIncidentOpensTimelineWithTheNoteOnly() {
        val plan = plan(DeepLinkEntry.Link(Route.ExportSheet(42)), normal.copy(incidentStored = { false }))

        assertEquals(listOf(Route.Status, Route.Timeline()), plan.backStack)
        assertNull(plan.sheet)
        assertEquals(DeepLinkNotice.INCIDENT_GONE, plan.notice)
    }

    @Test
    fun theExportSheetOfAllDataOpensOverStatus() {
        val plan = plan(DeepLinkEntry.Link(Route.ExportSheet()))

        assertEquals(listOf(Route.Status), plan.backStack)
        assertEquals(Route.ExportSheet(), plan.sheet)
    }

    @Test
    fun theTileOpensTheLockdownSheetOrStatus() {
        val tap = plan(DeepLinkEntry.TileTap)
        assertEquals(listOf(Route.Status), tap.backStack)
        assertEquals(Route.LockdownSheet(), tap.sheet)

        val longPress = plan(DeepLinkEntry.TileLongPress)
        assertEquals(listOf(Route.Status), longPress.backStack)
        assertNull(longPress.sheet)
    }

    @Test
    fun theWidgetOpensStatusOrTheSimScreen() {
        assertEquals(listOf(Route.Status), plan(DeepLinkEntry.Widget(null)).backStack)
        assertEquals(listOf(Route.Status, Route.Sim(1)), plan(DeepLinkEntry.Widget(1)).backStack)
    }

    @Test
    fun aTowerLinkOpensTheCellOverMapAndStatus() {
        val entry = requireNotNull(DeepLinkEntries.fromLink("nightjar-mast://tower/$cellKey"))

        assertEquals(listOf(Route.Status, Route.Map(), Route.Cell(cellKey)), plan(entry).backStack)
    }

    @Test
    fun withTheAppLockOnTheLockdownSheetAsksForTheCredentialFirst() {
        for (lock in listOf(true, null)) {
            val context = normal.copy(appLockOn = lock)
            assertTrue(plan(DeepLinkEntry.LockdownAction(42, null), context).unlockFirst)
            assertTrue(plan(DeepLinkEntry.TileTap, context).unlockFirst)
            assertTrue(plan(requireNotNull(DeepLinkEntries.fromLink("nightjar-mast://lockdown")), context).unlockFirst)
        }
        assertFalse(plan(DeepLinkEntry.Incident(42), normal.copy(appLockOn = true)).unlockFirst)
    }

    @Test
    fun aDeletedIncidentOpensTimelineWithTheNote() {
        val gone = normal.copy(incidentStored = { false })

        val plan = plan(DeepLinkEntry.Incident(42), gone)
        assertEquals(listOf(Route.Status, Route.Timeline()), plan.backStack)
        assertEquals(DeepLinkNotice.INCIDENT_GONE, plan.notice)

        val lockdown = plan(DeepLinkEntry.LockdownAction(42, null), gone)
        assertEquals(Route.Timeline(), lockdown.top)
        assertEquals(DeepLinkNotice.INCIDENT_GONE, lockdown.notice)
    }

    @Test
    fun anIncidentStoreThatCannotTellOpensTheIncident() {
        for (lookup in listOf<(Long) -> Boolean?>({ null }, { throw IllegalStateException("store closed") })) {
            val plan = plan(DeepLinkEntry.Incident(42), normal.copy(incidentStored = lookup))
            assertEquals(Route.Incident(42), plan.top)
            assertNull(plan.notice)
        }
    }

    @Test
    fun topLinksOpenTheirScreens() {
        assertEquals(listOf(Route.Status), plan(DeepLinkEntry.Link(Route.Status)).backStack)
        assertEquals(listOf(Route.Protect), plan(DeepLinkEntry.Link(Route.Protect)).backStack)
        assertEquals(listOf(Route.Status, Route.Health), plan(DeepLinkEntry.Link(Route.Health)).backStack)
    }
}
