package dev.nightjar.mast.alerts.route

import android.app.PendingIntent
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.Route
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class RouteIntentsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun intentIsExplicitAndCarriesActionAndExtras() {
        val route = Route.Incident(42)
        val intent = RouteIntents.open(context, route, RouteBackstack.TIMELINE)
        assertThat(intent.action).isEqualTo("dev.nightjar.mast.action.OPEN_ROUTE")
        assertThat(intent.`package`).isEqualTo(context.packageName)
        assertThat(intent.getStringExtra("backstack")).isEqualTo("timeline")
        assertThat(RouteIntents.decodeRoute(intent.getStringExtra("route"))).isEqualTo(route)
    }

    @Test
    fun backstackNoneIsWrittenAsNone() {
        val intent = RouteIntents.open(context, Route.Timeline("2026-11-22"), RouteBackstack.NONE)
        assertThat(intent.getStringExtra("backstack")).isEqualTo("none")
        assertThat(RouteIntents.decodeRoute(intent.getStringExtra("route")))
            .isEqualTo(Route.Timeline("2026-11-22"))
    }

    @Test
    fun routeJsonRoundTripsForSheetRoutes() {
        val routes = listOf(
            Route.LockdownSheet(1),
            Route.LockdownSheet(),
            Route.ShieldSheet("block_2g", 0),
            Route.Incident(7),
        )
        routes.forEach { assertThat(RouteIntents.decodeRoute(RouteIntents.encodeRoute(it))).isEqualTo(it) }
    }

    @Test
    fun badRouteTextDecodesToNull() {
        assertThat(RouteIntents.decodeRoute(null)).isNull()
        assertThat(RouteIntents.decodeRoute("not json")).isNull()
        assertThat(RouteIntents.decodeRoute("{\"type\":\"unknown\"}")).isNull()
    }

    @Test
    fun unknownBackstackNameDecodesToNull() {
        assertThat(RouteIntents.decodeBackstack("timeline")).isEqualTo(RouteBackstack.TIMELINE)
        assertThat(RouteIntents.decodeBackstack("none")).isEqualTo(RouteBackstack.NONE)
        assertThat(RouteIntents.decodeBackstack("other")).isNull()
        assertThat(RouteIntents.decodeBackstack(null)).isNull()
    }

    @Test
    fun pendingIntentIsImmutable() {
        val pending = RouteIntents.pending(
            context, Route.Incident(5), RouteBackstack.TIMELINE, 5, RouteAction.OPEN,
        )
        val flags = shadowOf(pending).flags
        assertThat(flags and PendingIntent.FLAG_IMMUTABLE).isNotEqualTo(0)
        assertThat(flags and PendingIntent.FLAG_MUTABLE).isEqualTo(0)
    }

    @Test
    fun pendingIntentIsExplicitAndCarriesTheExtras() {
        val route = Route.LockdownSheet(0)
        val pending = RouteIntents.pending(context, route, RouteBackstack.NONE, 9, RouteAction.LOCKDOWN)
        val intent = shadowOf(pending).savedIntent
        assertThat(intent.action).isEqualTo(RouteIntents.ACTION_OPEN_ROUTE)
        assertThat(intent.`package`).isEqualTo(context.packageName)
        assertThat(RouteIntents.decodeRoute(intent.getStringExtra(RouteIntents.EXTRA_ROUTE))).isEqualTo(route)
        assertThat(intent.getStringExtra(RouteIntents.EXTRA_BACKSTACK)).isEqualTo("none")
    }

    @Test
    fun requestCodeIsStableAndUniquePerIncidentAndAction() {
        val codes = mutableSetOf<Int>()
        for (incident in listOf(0L, 1L, 2L, 99_999_999L)) {
            for (action in RouteAction.entries) {
                val code = RouteIntents.requestCode(incident, action)
                assertThat(code).isEqualTo(RouteIntents.requestCode(incident, action))
                assertThat(codes.add(code)).isTrue()
            }
        }
    }

    @Test
    fun requestCodeStaysNonNegativeForAnyIncidentId() {
        listOf(Long.MAX_VALUE, -1L, Long.MIN_VALUE).forEach { id ->
            RouteAction.entries.forEach { assertThat(RouteIntents.requestCode(id, it)).isAtLeast(0) }
        }
    }

    @Test
    fun incidentsWithTheSameRequestCodeGiveDifferentPendingIntents() {
        val first = Route.Incident(5)
        val second = Route.Incident(100_000_005)
        assertThat(RouteIntents.requestCode(5, RouteAction.OPEN))
            .isEqualTo(RouteIntents.requestCode(100_000_005, RouteAction.OPEN))
        val a = RouteIntents.pending(context, first, RouteBackstack.TIMELINE, 5, RouteAction.OPEN)
        val b = RouteIntents.pending(context, second, RouteBackstack.TIMELINE, 100_000_005, RouteAction.OPEN)
        assertThat(a).isNotEqualTo(b)
        assertThat(shadowOf(a).savedIntent.filterEquals(shadowOf(b).savedIntent)).isFalse()
        assertThat(shadowOf(a).savedIntent.data).isNull()
    }
}
