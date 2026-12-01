package dev.nightjar.mast.app.wiring.alerts

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.content.AlertContentBuilder
import dev.nightjar.mast.alerts.content.AlertLevel
import dev.nightjar.mast.alerts.content.AnalyzerTexts
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationRow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class AlertPipelineAdaptersTest {

    private fun incident(id: Long = 1L, sims: Set<SimSlot> = setOf(SimSlot(0))) = Incident(
        id = IncidentId(id),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = sims,
        cells = emptyList(),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = NOW - 5_000L,
        endEpochMs = NOW - 1_000L,
        open = true,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private fun post(id: Long = 1L, kind: NotificationKind = NotificationKind.HEADS_UP) = Decision.Post(
        incidentId = IncidentId(id),
        kind = kind,
        channel = if (kind == NotificationKind.HEADS_UP) AlertChannelId.LIKELY else AlertChannelId.WORTH,
        verdict = Verdict.LIKELY_ATTACK,
        sims = setOf(SimSlot(0)),
        reason = null,
        supersedesHeld = false,
    )

    private class RecordingNotifier(private val fail: Boolean = false) : Notifier {
        val posts = ArrayList<AlertRequest>()
        val resolved = ArrayList<IncidentId>()

        override suspend fun post(alert: AlertRequest) {
            check(!fail) { "post failed" }
            posts += alert
        }

        override suspend fun resolve(incidentId: IncidentId) {
            check(!fail) { "resolve failed" }
            resolved += incidentId
        }

        override suspend fun cancel(incidentId: IncidentId) = Unit
    }

    private fun adapter(
        result: PostResult,
        fallback: Notifier,
        content: suspend (Incident, Long) -> AlertContent = { incident, now -> Companion.content(incident, now) },
    ): Pair<PipelineAlertPost, MutableList<Decision>> {
        val posted = ArrayList<Decision>()
        val port = PipelineAlertPost(
            poster = { decision, _, _ ->
                posted += decision
                result
            },
            content = content,
            fallback = fallback,
            wallMs = { NOW },
        )
        return port to posted
    }

    @Test
    fun `a good post goes only through the poster`() = runTest {
        val fallback = RecordingNotifier()
        val (port, posted) = adapter(PostResult.POSTED, fallback)

        assertThat(port.post(post(), incident())).isEqualTo(PostResult.POSTED)
        assertThat(posted).hasSize(1)
        assertThat(fallback.posts).isEmpty()
    }

    @Test
    fun `a blocked channel shows nothing through either path`() = runTest {
        val fallback = RecordingNotifier()
        val (port, _) = adapter(PostResult.BLOCKED, fallback)

        assertThat(port.post(post(), incident())).isEqualTo(PostResult.BLOCKED)
        assertThat(fallback.posts).isEmpty()
    }

    @Test
    fun `a failed post goes to the fallback once, quiet unless it is a heads-up`() = runTest {
        val fallback = RecordingNotifier()
        val (port, _) = adapter(PostResult.FAILED, fallback)

        assertThat(port.post(post(1L, NotificationKind.HEADS_UP), incident(1L))).isEqualTo(PostResult.POSTED)
        assertThat(port.post(post(2L, NotificationKind.SILENT), incident(2L))).isEqualTo(PostResult.POSTED)

        assertThat(fallback.posts.map { it.quiet }).containsExactly(false, true).inOrder()
        assertThat(fallback.posts.first().sim).isEqualTo(SimSlot(0))
        assertThat(fallback.posts.first().openedMs).isEqualTo(NOW - 5_000L)
    }

    @Test
    fun `content that cannot be built goes to the fallback and never to the poster`() = runTest {
        val fallback = RecordingNotifier()
        val (port, posted) = adapter(PostResult.POSTED, fallback, content = { _, _ -> error("no texts") })

        assertThat(port.post(post(), incident(sims = setOf(SimSlot(0), SimSlot(1))))).isEqualTo(PostResult.POSTED)
        assertThat(posted).isEmpty()
        assertThat(fallback.posts.single().sim).isEqualTo(SimSlot.DEVICE)
    }

    @Test
    fun `a failed back to normal resolves through the fallback`() = runTest {
        val fallback = RecordingNotifier()
        val (port, _) = adapter(PostResult.CONTENT_MISMATCH, fallback)

        val result = port.post(Decision.BackToNormal(IncidentId(4L), Verdict.LIKELY_ATTACK, setOf(SimSlot(0))), incident(4L))

        assertThat(result).isEqualTo(PostResult.POSTED)
        assertThat(fallback.resolved).containsExactly(IncidentId(4L))
    }

    @Test
    fun `a fallback that throws gives a failed result`() = runTest {
        val (port, _) = adapter(PostResult.FAILED, RecordingNotifier(fail = true))

        assertThat(port.post(post(), incident())).isEqualTo(PostResult.FAILED)
    }

    @Test
    fun `mute rows map to records and a row with no valid slot is left out`() {
        val row = MuteRow(id = 3, signalId = "forced_2g", simId = 1, mutedMs = 10, untilMs = 20, source = "incident")

        val record = StoreMuteLog.recordOf(row)

        assertThat(record?.sim).isEqualTo(SimSlot(1))
        assertThat(record?.source).isEqualTo(MuteSource.INCIDENT)
        assertThat(StoreMuteLog.recordOf(row.copy(simId = null))?.sim).isNull()
        assertThat(StoreMuteLog.recordOf(row.copy(simId = -1))?.sim).isEqualTo(SimSlot.DEVICE)
        assertThat(StoreMuteLog.recordOf(row.copy(simId = -2))).isNull()
        assertThat(StoreMuteLog.recordOf(row.copy(simId = Long.MAX_VALUE))).isNull()
        assertThat(StoreMuteLog.recordOf(row.copy(source = "future"))?.source).isEqualTo(MuteSource.SETTINGS)
    }

    @Test
    fun `notification rows keep their digest ID and delivery time`() {
        val row = NotificationRow(
            id = 9,
            tsMs = 5,
            incidentId = 2,
            simId = 0,
            kind = "suppressed",
            suppressedReason = "frequency",
            digestId = 11,
            deliveredMs = null,
        )

        val logged = StoreNotificationLog.loggedOf(row)

        assertThat(logged.id).isEqualTo(9L)
        assertThat(logged.digestId).isEqualTo(11L)
        assertThat(logged.row.kind).isEqualTo("suppressed")
        assertThat(logged.row.suppressedReason).isEqualTo("frequency")
        assertThat(logged.row.deliveredMs).isNull()
    }

    private companion object {
        const val NOW: Long = 1_700_000_000_000L

        fun content(incident: Incident, now: Long): AlertContent =
            AlertContentBuilder(AnalyzerTexts { null }).build(incident, tower = null, nowMs = now, level = AlertLevel.GLANCE)
    }
}
