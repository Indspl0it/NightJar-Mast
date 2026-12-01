package dev.nightjar.mast.ui.surface.router

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SurfaceRouteIntentsTest {

    @Test
    fun openRouteIntentUsesTheSharedActionAndExtraNames() {
        // These names are the contract with the shell and the notification intents. They never change.
        assertThat(SurfaceRouteIntents.ACTION_OPEN_ROUTE).isEqualTo("dev.nightjar.mast.action.OPEN_ROUTE")
        assertThat(SurfaceRouteIntents.EXTRA_ROUTE).isEqualTo("route")
        assertThat(SurfaceRouteIntents.EXTRA_BACKSTACK).isEqualTo("backstack")
        assertThat(SurfaceRouteIntents.BACKSTACK_NONE).isEqualTo("none")
    }

    @Test
    fun openRouteIntentIsPackageScopedAndCarriesTheRoute() {
        val intent = SurfaceRouteIntents.openRoute(PACKAGE, Route.Status)

        assertThat(intent.action).isEqualTo("dev.nightjar.mast.action.OPEN_ROUTE")
        assertThat(intent.`package`).isEqualTo(PACKAGE)
        assertThat(intent.data).isNull()
        assertThat(intent.getStringExtra("backstack")).isEqualTo("none")
        val routeJson = checkNotNull(intent.getStringExtra("route"))
        assertThat(Json.decodeFromString(Route.serializer(), routeJson)).isEqualTo(Route.Status)
    }

    @Test
    fun openRouteIntentCarriesOnlyTheTwoExtras() {
        val intent = SurfaceRouteIntents.openRoute(PACKAGE, Route.Status)
        assertThat(intent.extras?.keySet()).containsExactly("route", "backstack")
    }

    @Test
    fun openRouteIntentStartsTheShellInItsOwnTask() {
        val intent = SurfaceRouteIntents.openRoute(PACKAGE, Route.Status)
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK).isNotEqualTo(0)
        assertThat(intent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP).isNotEqualTo(0)
    }

    @Test
    fun encodedRouteMatchesTheNotificationEncoding() {
        // The notification intents encode with the same settings, so the shell decodes both alike.
        val expected = Json { encodeDefaults = true }.encodeToString(Route.serializer(), Route.Status)
        assertThat(SurfaceRouteIntents.encodeRoute(Route.Status)).isEqualTo(expected)
    }

    @Test
    fun routesWithArgumentsRoundTrip() {
        val routes = listOf(Route.Incident(7), Route.Timeline("2026-11-22"), Route.LockdownSheet())
        routes.forEach { route ->
            val json = SurfaceRouteIntents.encodeRoute(route)
            assertThat(Json.decodeFromString(Route.serializer(), json)).isEqualTo(route)
        }
    }

    @Test
    fun twoRoutesGiveIntentsThatAndroidKeepsApart() {
        val status = SurfaceRouteIntents.openRoute(PACKAGE, Route.Status)
        val incident = SurfaceRouteIntents.openRoute(PACKAGE, Route.Incident(7))
        assertThat(status.filterEquals(incident)).isFalse()
        assertThat(status.filterEquals(SurfaceRouteIntents.openRoute(PACKAGE, Route.Status))).isTrue()
    }

    private companion object {
        const val PACKAGE = "dev.nightjar.mast"
    }
}
