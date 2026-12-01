package dev.nightjar.mast.alerts.digest

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.post.ActiveAlert
import dev.nightjar.mast.alerts.post.PostSink
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class DigestPosterTest {

    private class Sink : PostSink {
        val posted = LinkedHashMap<Pair<String, Int>, Notification>()
        var blocked = false
        var fail = false

        override fun notify(tag: String, id: Int, notification: Notification) {
            if (fail) throw IllegalStateException("system refused")
            posted[tag to id] = notification
        }

        override fun cancel(tag: String, id: Int) {
            posted.remove(tag to id)
        }

        override fun canPost(channelId: String): Boolean = !blocked

        override fun active(): List<ActiveAlert> = emptyList()
    }

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val sink = Sink()
    private val poster = DigestPoster(context, sink)

    private fun item(incident: Long, verdict: Verdict = Verdict.WORTH_A_LOOK, sims: Set<SimSlot> = setOf(SimSlot(0)), closed: Boolean = false) =
        HeldItem(incident, IncidentId(incident), verdict, sims, closed, AT_MS + incident)

    private fun digest(vararg items: HeldItem) = Digest(items.toList(), LocalDate.of(2026, 11, 23), AT_MS)

    private fun lines(n: Notification): List<String> =
        n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().map { it.toString() }

    @Test
    fun `the digest shows on the digest channel with one line per item`() {
        val result = poster.post(
            digest(
                item(1),
                item(2, sims = setOf(SimSlot(1))),
                item(3, closed = true),
                item(4, Verdict.LIKELY_ATTACK, sims = setOf(SimSlot.DEVICE)),
            ),
        )

        assertThat(result).isEqualTo(DigestPostResult.POSTED)
        val n = sink.posted.getValue(DigestPoster.TAG to DigestPoster.ID)
        assertThat(n.channelId).isEqualTo(AlertChannelId.DIGEST)
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo("4 alerts held overnight")
        assertThat(lines(n)).containsExactly(
            "Suspicious · SIM 1",
            "Suspicious · SIM 2",
            "Back to normal · SIM 1",
            "Threat · This phone",
        ).inOrder()
        assertThat(n.contentIntent).isNotNull()
        assertThat(n.`when`).isEqualTo(AT_MS)
    }

    @Test
    fun `the lock screen shows only the app name`() {
        poster.post(digest(item(1)))

        val n = sink.posted.values.single()
        assertThat(n.visibility).isEqualTo(Notification.VISIBILITY_PRIVATE)
        assertThat(n.publicVersion.extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo("NightJar")
        assertThat(n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT)).isNull()
    }

    @Test
    fun `one item gives a singular title`() {
        poster.post(digest(item(1)))

        assertThat(sink.posted.values.single().extras.getCharSequence(Notification.EXTRA_TITLE).toString()).isEqualTo("1 alert held overnight")
    }

    @Test
    fun `more than five items show five lines and the number left out`() {
        poster.post(digest(*(1L..7L).map { item(it) }.toTypedArray()))

        val n = sink.posted.values.single()
        assertThat(lines(n)).hasSize(DigestPoster.MAX_LINES)
        assertThat(n.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT).toString()).isEqualTo("And 2 more")
    }

    @Test
    fun `two SIMs on one item name both SIMs`() {
        poster.post(digest(item(1, sims = setOf(SimSlot(0), SimSlot(1)))))

        assertThat(lines(sink.posted.values.single())).containsExactly("Suspicious · Both SIMs")
    }

    @Test
    fun `a blocked channel posts nothing`() {
        sink.blocked = true

        assertThat(poster.post(digest(item(1)))).isEqualTo(DigestPostResult.BLOCKED)
        assertThat(sink.posted).isEmpty()
    }

    @Test
    fun `a refused post is a failure, not a crash`() {
        sink.fail = true

        assertThat(poster.post(digest(item(1)))).isEqualTo(DigestPostResult.FAILED)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a digest needs at least one item`() {
        Digest(emptyList(), LocalDate.of(2026, 11, 23), AT_MS)
    }

    private companion object {
        const val AT_MS: Long = 1_795_420_800_000L
    }
}
