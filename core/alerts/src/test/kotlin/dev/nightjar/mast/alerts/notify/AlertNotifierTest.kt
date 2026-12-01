package dev.nightjar.mast.alerts.notify

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AlertNotifierTest {

    private class Sink : NoticeSink {
        val posted = LinkedHashMap<Pair<String, Int>, Notification>()
        val cancelled = ArrayList<Pair<String, Int>>()
        var blocked = false
        var fail = false

        override fun notify(tag: String, id: Int, notification: Notification) {
            if (fail) throw SecurityException("no permission")
            posted[tag to id] = notification
        }

        override fun cancel(tag: String, id: Int) {
            cancelled += tag to id
            posted.remove(tag to id)
        }

        override fun canPost(channelId: String): Boolean = !blocked
    }

    private val savedZone: java.util.TimeZone = java.util.TimeZone.getDefault()

    @org.junit.Before
    fun fixTheTimeZone() = java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))

    @org.junit.After
    fun restoreTheTimeZone() = java.util.TimeZone.setDefault(savedZone)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = Sink()
    private val notifier = AlertNotifier(context, sink)

    private fun request(verdict: Verdict = Verdict.LIKELY_ATTACK, quiet: Boolean = false, id: Long = 5) = AlertRequest(
        incidentId = IncidentId(id),
        type = IncidentType.FORCED_2G,
        verdict = verdict,
        sim = SimSlot(0),
        openedMs = 1_000L,
        quiet = quiet,
    )

    private fun shown(id: Long = 5): Notification? = sink.posted[AlertNotifier.TAG to AlertNotifier.notificationId(IncidentId(id))]

    @Test
    fun aLikelyAttackInTheNormalStateIsAHeadsUpThatOpensTheIncident() = runTest {
        notifier.post(request())

        val n = checkNotNull(shown())
        assertThat(n.channelId).isEqualTo(AlertChannelId.LIKELY)
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .isEqualTo("Threat · " + context.getString(R.string.alert_forced_2g_title))
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()).isEqualTo("SIM 1 · 00:00")
        assertThat(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
            .isEqualTo("SIM 1 · 00:00\n" + context.getString(R.string.alert_forced_2g_summary))
        assertThat(n.actions).isNull()
        val route = RouteIntents.decodeRoute(shadowOf(n.contentIntent).savedIntent.getStringExtra(RouteIntents.EXTRA_ROUTE))
        assertThat(route).isEqualTo(Route.Incident(5))
    }

    @Test
    fun quietAndWorthALookGoToTheSilentChannel() = runTest {
        notifier.post(request(quiet = true, id = 1))
        notifier.post(request(verdict = Verdict.WORTH_A_LOOK, id = 2))

        assertThat(checkNotNull(shown(1)).channelId).isEqualTo(AlertChannelId.WORTH)
        assertThat(checkNotNull(shown(2)).channelId).isEqualTo(AlertChannelId.WORTH)
    }

    @Test
    fun anInfoAlertIsNeverAHeadsUpEvenWhenNotQuiet() = runTest {
        notifier.post(request(verdict = Verdict.INFO, quiet = false, id = 3))

        assertThat(checkNotNull(shown(3)).channelId).isEqualTo(AlertChannelId.WORTH)
    }

    @Test
    fun aBlockedChannelOrAFailingSinkPostsNothingAndNeverThrows() = runTest {
        sink.blocked = true
        notifier.post(request(id = 1))
        sink.blocked = false
        sink.fail = true
        notifier.post(request(id = 2))
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun resolveReplacesOnlyAnAlertThisProcessPosted() = runTest {
        notifier.resolve(IncidentId(9))
        assertThat(sink.posted).isEmpty()

        notifier.post(request())
        notifier.resolve(IncidentId(5))
        val n = checkNotNull(shown())
        assertThat(n.channelId).isEqualTo(AlertChannelId.NORMAL)
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            .isEqualTo(context.getString(R.string.alert_resolved_title))
    }

    @Test
    fun cancelRemovesTheAlertAndResolveThenDoesNothing() = runTest {
        notifier.post(request())
        notifier.cancel(IncidentId(5))
        assertThat(shown()).isNull()
        notifier.resolve(IncidentId(5))
        assertThat(shown()).isNull()
    }

    @Test
    fun everyIncidentTypeHasTexts() {
        for (type in IncidentType.entries) {
            val (title, summary) = AlertNotifier.textsOf(type)
            assertThat(context.getString(title)).isNotEmpty()
            assertThat(context.getString(summary)).isNotEmpty()
        }
    }
}
