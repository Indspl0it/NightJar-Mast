package dev.nightjar.mast.ui.surface.router

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.DeepLinks
import dev.nightjar.mast.core.api.nav.Route
import org.junit.Test

class SurfaceRouterTest {

    @Test
    fun tilePreferencesRequestOpensStatus() {
        assertThat(SurfaceRouter.routeFor(QS_TILE_PREFERENCES, null)).isEqualTo(Route.Status)
    }

    @Test
    fun absentOrEmptyActionIsRejected() {
        assertThat(SurfaceRouter.routeFor(null, null)).isNull()
        assertThat(SurfaceRouter.routeFor("", null)).isNull()
    }

    @Test
    fun actionLongerThanTheCapIsRejected() {
        val padded = QS_TILE_PREFERENCES + "x".repeat(SurfaceRouter.MAX_ACTION_LENGTH)
        assertThat(padded.length).isGreaterThan(SurfaceRouter.MAX_ACTION_LENGTH)
        assertThat(SurfaceRouter.routeFor(padded, null)).isNull()
    }

    @Test
    fun actionAtTheCapIsCheckedAndRejectedWhenUnknown() {
        val atCap = "a".repeat(SurfaceRouter.MAX_ACTION_LENGTH)
        assertThat(SurfaceRouter.routeFor(atCap, null)).isNull()
    }

    @Test
    fun theTilePreferencesActionFitsUnderTheCap() {
        assertThat(QS_TILE_PREFERENCES.length).isAtMost(SurfaceRouter.MAX_ACTION_LENGTH)
    }

    @Test
    fun otherActionsAreRejected() {
        val others = listOf(
            "android.intent.action.VIEW",
            "android.intent.action.MAIN",
            "dev.nightjar.mast.action.OPEN_ROUTE",
            "android.service.quicksettings.action.QS_TILE",
            QS_TILE_PREFERENCES.uppercase(),
            "$QS_TILE_PREFERENCES ",
        )
        others.forEach { assertThat(SurfaceRouter.routeFor(it, null)).isNull() }
    }

    @Test
    fun intentWithDataIsRejectedEvenWithTheTileAction() {
        // Deep links belong to the protected alias of the shell, never to this router.
        assertThat(SurfaceRouter.routeFor(QS_TILE_PREFERENCES, DeepLinks.STATUS)).isNull()
        assertThat(SurfaceRouter.routeFor(QS_TILE_PREFERENCES, "nightjar-mast://incident/7")).isNull()
        assertThat(SurfaceRouter.routeFor(QS_TILE_PREFERENCES, "https://example.com/")).isNull()
        assertThat(SurfaceRouter.routeFor(QS_TILE_PREFERENCES, "")).isNull()
    }

    @Test
    fun deepLinkWithViewActionIsRejected() {
        assertThat(SurfaceRouter.routeFor("android.intent.action.VIEW", "nightjar-mast://incident/7")).isNull()
    }

    private companion object {
        const val QS_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
    }
}
