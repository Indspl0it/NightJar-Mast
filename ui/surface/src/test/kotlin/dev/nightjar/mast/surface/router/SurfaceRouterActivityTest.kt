package dev.nightjar.mast.ui.surface.router

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.nav.Route
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SurfaceRouterActivityTest {

    private val application: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun tileLongPressForwardsOneOpenRouteIntentForStatusAndFinishes() {
        val activity = launch(Intent(QS_TILE_PREFERENCES))

        val forwarded = shadowOf(activity).nextStartedActivity
        assertThat(forwarded).isNotNull()
        assertThat(forwarded.action).isEqualTo("dev.nightjar.mast.action.OPEN_ROUTE")
        assertThat(forwarded.`package`).isEqualTo(application.packageName)
        assertThat(forwarded.getStringExtra("backstack")).isEqualTo("none")
        assertThat(decode(forwarded.getStringExtra("route"))).isEqualTo(Route.Status)
        assertThat(shadowOf(activity).nextStartedActivity).isNull()
        assertThat(activity.isFinishing).isTrue()
    }

    @Test
    fun extrasOfTheIncomingIntentAreNeverTrusted() {
        val incoming = Intent(QS_TILE_PREFERENCES)
            .putExtra("route", SurfaceRouteIntents.encodeRoute(Route.Incident(7)))
            .putExtra("backstack", "timeline")
            .putExtra("unexpected", 42)
        val activity = launch(incoming)

        val forwarded = shadowOf(activity).nextStartedActivity
        assertThat(decode(forwarded.getStringExtra("route"))).isEqualTo(Route.Status)
        assertThat(forwarded.getStringExtra("backstack")).isEqualTo("none")
        assertThat(forwarded.extras?.keySet()).containsExactly("route", "backstack")
    }

    @Test
    fun unknownActionForwardsNothingAndFinishes() {
        val activity = launch(Intent("android.intent.action.VIEW"))
        assertThat(shadowOf(activity).nextStartedActivity).isNull()
        assertThat(activity.isFinishing).isTrue()
    }

    @Test
    fun intentWithoutActionForwardsNothingAndFinishes() {
        val activity = launch(Intent())
        assertThat(shadowOf(activity).nextStartedActivity).isNull()
        assertThat(activity.isFinishing).isTrue()
    }

    @Test
    fun deepLinkSentToTheRouterForwardsNothing() {
        val activity = launch(Intent(QS_TILE_PREFERENCES, Uri.parse("nightjar-mast://incident/7")))
        assertThat(shadowOf(activity).nextStartedActivity).isNull()
        assertThat(activity.isFinishing).isTrue()
    }

    @Test
    fun recreatedActivityDoesNotForwardAgain() {
        val activity = Robolectric.buildActivity(SurfaceRouterActivity::class.java, Intent(QS_TILE_PREFERENCES))
            .create(Bundle())
            .get()
        assertThat(shadowOf(activity).nextStartedActivity).isNull()
        assertThat(activity.isFinishing).isTrue()
    }

    @Test
    fun missingShellDoesNotCrashTheRouter() {
        // No activity in the test app handles the open-route action, so the start fails.
        shadowOf(application).checkActivities(true)
        val activity = launch(Intent(QS_TILE_PREFERENCES))
        assertThat(activity.isFinishing).isTrue()
    }

    private fun launch(intent: Intent): SurfaceRouterActivity =
        Robolectric.buildActivity(SurfaceRouterActivity::class.java, intent).create().get()

    private fun decode(json: String?): Route? = json?.let { Json.decodeFromString(Route.serializer(), it) }

    private companion object {
        const val QS_TILE_PREFERENCES = "android.service.quicksettings.action.QS_TILE_PREFERENCES"
    }
}
