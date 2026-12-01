package dev.nightjar.mast.app.nav

import dev.nightjar.mast.core.api.nav.DeepLinks
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.CheckKind
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeepLinkIntentsTest {

    private val view = DeepLinkIntents.ACTION_VIEW

    @Test
    fun validLinksMapToTheirRoutes() {
        assertEquals(Route.Status, DeepLinkIntents.routeFor(view, DeepLinks.STATUS))
        assertEquals(Route.Protect, DeepLinkIntents.routeFor(view, DeepLinks.PROTECT))
        assertEquals(Route.Monitoring, DeepLinkIntents.routeFor(view, DeepLinks.MONITORING))
        // The old health link opens the monitoring screen.
        assertEquals(Route.Monitoring, DeepLinkIntents.routeFor(view, DeepLinks.HEALTH))
        assertEquals(Route.LockdownSheet(), DeepLinkIntents.routeFor(view, DeepLinks.LOCKDOWN))
        assertEquals(Route.Incident(12), DeepLinkIntents.routeFor(view, "nightjar-mast://incident/12"))
    }

    @Test
    fun onlyTheViewActionIsRead() {
        assertNull(DeepLinkIntents.routeFor(null, DeepLinks.STATUS))
        assertNull(DeepLinkIntents.routeFor("android.intent.action.MAIN", DeepLinks.STATUS))
        assertNull(DeepLinkIntents.routeFor("android.intent.action.SEND", DeepLinks.STATUS))
    }

    @Test
    fun missingOrEmptyLinkGivesNoRoute() {
        assertNull(DeepLinkIntents.routeFor(view, null))
        assertNull(DeepLinkIntents.routeFor(view, ""))
    }

    @Test
    fun invalidLinksGiveNoRoute() {
        val bad = listOf(
            "https://status",
            "nightjar-mast://unknown",
            "nightjar-mast://incident/0",
            "nightjar-mast://incident/-4",
            "nightjar-mast://incident/abc",
            "nightjar-mast://incident/1/2",
            "nightjar-mast://status/extra",
            "nightjar-mast://tower/not-a-cell-key",
            "nightjar mast://status",
            "nightjar-mast://",
        )
        for (link in bad) {
            assertNull(DeepLinkIntents.routeFor(view, link), link)
        }
    }

    @Test
    fun overlongLinkIsRefusedBeforeParsing() {
        val padding = "a".repeat(DeepLinkIntents.MAX_LINK_LENGTH)
        assertNull(DeepLinkIntents.routeFor(view, "${DeepLinks.STATUS}?q=$padding"))
    }

    @Test
    fun pendingLinkSurvivesSaveAndRestore() {
        val routes = listOf(
            Route.Status,
            Route.Protect,
            Route.Monitoring,
            Route.LockdownSheet(),
            Route.Check(CheckKind.MODEM),
            Route.Sim(1),
            Route.Incident(12),
            Route.Incident(Long.MAX_VALUE),
        )
        for (route in routes) {
            val saved = DeepLinkIntents.savePending(route)
            assertEquals(route, DeepLinkIntents.restorePending(saved), "route $route saved as $saved")
        }
    }

    @Test
    fun oldRouteSavesAsTheLinkOfItsNewRoute() {
        assertEquals(Route.Monitoring, DeepLinkIntents.restorePending(DeepLinkIntents.savePending(Route.Health)))
    }

    @Test
    fun noPendingLinkSavesNothing() {
        assertNull(DeepLinkIntents.savePending(null))
        assertNull(DeepLinkIntents.restorePending(null))
    }

    @Test
    fun routeWithoutALinkSavesNothing() {
        assertNull(DeepLinkIntents.savePending(Route.Settings))
        assertNull(DeepLinkIntents.savePending(Route.LockdownSheet(1)))
    }

    @Test
    fun badSavedLinkRestoresAsNoPendingLink() {
        val bad = listOf(
            "",
            "garbage",
            "nightjar-mast://unknown",
            "nightjar-mast://incident/0",
            DeepLinks.STATUS + "?q=" + "a".repeat(DeepLinkIntents.MAX_LINK_LENGTH),
        )
        for (saved in bad) {
            assertNull(DeepLinkIntents.restorePending(saved), saved)
        }
    }

    @Test
    fun linkAtTheLengthLimitIsStillParsed() {
        val base = "${DeepLinks.STATUS}?q="
        val link = base + "a".repeat(DeepLinkIntents.MAX_LINK_LENGTH - base.length)

        assertEquals(DeepLinkIntents.MAX_LINK_LENGTH, link.length)
        assertEquals(Route.Status, DeepLinkIntents.routeFor(view, link))
    }
}
