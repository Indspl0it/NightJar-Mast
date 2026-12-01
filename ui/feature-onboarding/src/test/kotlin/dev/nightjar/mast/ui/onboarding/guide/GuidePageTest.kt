package dev.nightjar.mast.ui.onboarding.guide

import dev.nightjar.mast.core.api.nav.Route
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GuidePageTest {
    @Test
    fun everyListedPageHasItsOwnId() {
        assertEquals(GuidePage.entries.size, GuidePage.entries.map { it.id }.toSet().size)
    }

    @Test
    fun fixedPageIdsOpenTheirPage() {
        assertEquals(GuidePage.LEGEND, GuidePage.of(Route.Guide.PAGE_LEGEND))
        assertEquals(GuidePage.LIMITS, GuidePage.of(Route.Guide.PAGE_LIMITS))
        assertEquals(GuidePage.HOW, GuidePage.of(Route.Guide.PAGE_HOW_IT_WORKS))
        assertEquals(GuidePage.LSPOSED, GuidePage.of(GUIDE_PAGE_LSPOSED))
    }

    @Test
    fun unknownIdHasNoPage() {
        assertNull(GuidePage.of("help-9g"))
        assertNull(GuidePage.of(Route.Guide.PAGE_HOME))
    }

    @Test
    fun lsposedPageIdIsAValidRouteId() {
        assertEquals(GUIDE_PAGE_LSPOSED, Route.Guide(GUIDE_PAGE_LSPOSED).page)
    }
}
