package dev.nightjar.mast.alerts.pipeline

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.TestIncidents
import dev.nightjar.mast.alerts.decide.TestIncidents.MINUTE
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_1
import dev.nightjar.mast.alerts.decide.TestIncidents.SIM_2
import dev.nightjar.mast.alerts.decide.TestIncidents.T0
import dev.nightjar.mast.alerts.mute.ActiveMutes
import dev.nightjar.mast.alerts.mute.MuteRecord
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

/** End-to-end alert pipeline: incident changes in, posts and log rows out. */
@OptIn(ExperimentalCoroutinesApi::class)
class AlertPipelineTest {
    private val updates = MutableSharedFlow<IncidentUpdate>()
    private val settings = MutableStateFlow(AlertSettings())
    private val mutes = MutableStateFlow(ActiveMutes(known = true, mutes = emptyList()))
    private var enabled = true
    private val clock = FakeClock(startWallMs = T0)
    private val log = FakeNotificationLog()
    private val stateStore = FakeStateStore()
    private val post = RecordingPost { enabled }

    private fun TestScope.started(store: FakeStateStore = stateStore): AlertPipeline {
        val pipeline = AlertPipeline(
            updates = updates,
            settings = settings,
            mutes = mutes,
            post = post,
            log = log,
            stateStore = store,
            notificationsEnabled = { enabled },
            clock = clock,
            scope = backgroundScope,
        )
        assertThat(pipeline.start()).isNotNull()
        runCurrent()
        return pipeline
    }

    private suspend fun TestScope.send(update: IncidentUpdate) {
        updates.emit(update)
        runCurrent()
    }

    private fun likely(id: Long, sims: Set<SimSlot> = setOf(SIM_1)): Incident =
        TestIncidents.incident(id = id, verdict = Verdict.LIKELY_ATTACK, sims = sims)

    private fun worth(id: Long): Incident = TestIncidents.incident(id = id, verdict = Verdict.WORTH_A_LOOK)

    @Test
    fun `an incident event is posted at once and logged as delivered`() = runTest {
        started()
        send(TestIncidents.opened(likely(1)))

        // No virtual time passed: the post follows the event with no wait.
        assertThat(testScheduler.currentTime).isEqualTo(0L)
        val shown = post.shown.single() as Decision.Post
        assertThat(shown.kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(shown.channel).isEqualTo(AlertChannelId.LIKELY)
        val row = log.rows.single().row
        assertThat(row.kind).isEqualTo("heads_up")
        assertThat(row.incidentId).isEqualTo(1L)
        assertThat(row.simId).isEqualTo(0L)
        assertThat(row.verdict).isEqualTo(Verdict.LIKELY_ATTACK.code)
        assertThat(row.deliveredMs).isEqualTo(T0)
    }

    @Test
    fun `with notifications blocked the decisions are still logged and the block is exposed`() = runTest {
        enabled = false
        val pipeline = started()
        assertThat(pipeline.notificationsBlocked.value).isTrue()

        send(TestIncidents.opened(likely(1)))
        send(TestIncidents.opened(worth(2)))
        assertThat(log.kinds()).containsExactly("heads_up", "silent").inOrder()
        assertThat(log.rows.map { it.row.deliveredMs }).containsExactly(null, null)

        enabled = true
        assertThat(pipeline.refreshPermission()).isFalse()
        assertThat(pipeline.notificationsBlocked.value).isFalse()
    }

    @Test
    fun `a permission check that throws reads as blocked`() = runTest {
        val pipeline = AlertPipeline(
            updates, settings, mutes, post, log, stateStore,
            notificationsEnabled = { throw SecurityException("no access") },
            clock = clock,
            scope = backgroundScope,
        )
        assertThat(pipeline.notificationsBlocked.value).isTrue()
    }

    @Test
    fun `a blocked post leaves no back to normal for its close`() = runTest {
        enabled = false
        started()
        val incident = likely(1)
        send(TestIncidents.opened(incident))
        enabled = true
        send(TestIncidents.closed(incident))
        assertThat(post.shown).hasSize(1)
        assertThat(log.kinds()).containsExactly("heads_up")
    }

    @Test
    fun `a close after a post replaces it with back to normal`() = runTest {
        started()
        val incident = likely(1)
        send(TestIncidents.opened(incident))
        clock.advanceMs(10 * MINUTE)
        send(TestIncidents.closed(incident))
        assertThat(post.shown.last()).isInstanceOf(Decision.BackToNormal::class.java)
        assertThat(log.kinds()).containsExactly("heads_up", "back_to_normal").inOrder()
        assertThat(log.rows.last().row.deliveredMs).isEqualTo(T0 + 10 * MINUTE)
    }

    @Test
    fun `an alert held for the digest tells the digest scheduler once for each held row`() = runTest {
        settings.value = AlertSettings(frequency = AlertFrequency.FEWER)
        var held = 0
        val pipeline = AlertPipeline(
            updates, settings, mutes, post, log, stateStore,
            notificationsEnabled = { enabled },
            clock = clock,
            scope = backgroundScope,
            onHeldForDigest = { held++ },
        )
        pipeline.start()
        runCurrent()

        send(TestIncidents.opened(likely(1)))
        send(TestIncidents.opened(worth(2)))

        val heldRows = log.rows.count { AlertPipeline.isHeldForDigest(it) }
        assertThat(heldRows).isAtLeast(1)
        assertThat(held).isEqualTo(heldRows)
    }

    @Test
    fun `heads-up windows stay over a restart`() = runTest {
        started()
        send(TestIncidents.opened(likely(1)))
        clock.advanceMs(10 * MINUTE)

        val restarted = AlertPipeline(
            updates, settings, mutes, post, log, stateStore,
            { enabled }, clock, backgroundScope,
        )
        restarted.onUpdate(TestIncidents.opened(likely(2)))
        val second = post.shown.last() as Decision.Post
        assertThat(second.kind).isEqualTo(NotificationKind.SILENT)
        assertThat(log.rows.last().row.suppressedReason).isEqualTo("rate_limit")
    }

    @Test
    fun `a heads-up on the other SIM is not rate limited`() = runTest {
        started()
        send(TestIncidents.opened(likely(1, setOf(SIM_1))))
        clock.advanceMs(MINUTE)
        send(TestIncidents.opened(likely(2, setOf(SIM_2))))
        assertThat(post.shown.map { (it as Decision.Post).kind })
            .containsExactly(NotificationKind.HEADS_UP, NotificationKind.HEADS_UP).inOrder()
    }

    @Test
    fun `a post that replaces a digest hold takes the held row out of the digest`() = runTest {
        settings.value = AlertSettings(frequency = AlertFrequency.FEWER)
        started()
        val incident = worth(1)
        send(TestIncidents.opened(incident))
        assertThat(log.rows.single { AlertPipeline.isHeldForDigest(it) }.row.incidentId).isEqualTo(1L)

        clock.advanceMs(MINUTE)
        send(TestIncidents.raised(incident.copy(verdict = Verdict.LIKELY_ATTACK), Verdict.WORTH_A_LOOK))
        assertThat((post.shown.single() as Decision.Post).supersedesHeld).isTrue()
        assertThat(log.rows.none { AlertPipeline.isHeldForDigest(it) }).isTrue()
        assertThat(log.rows.first().row.deliveredMs).isEqualTo(T0 + MINUTE)
    }

    @Test
    fun `a muted signal posts nothing and logs muted`() = runTest {
        mutes.value = ActiveMutes(
            known = true,
            mutes = listOf(
                MuteRecord(
                    id = 1,
                    signalId = TestIncidents.SIGNAL,
                    sim = null,
                    mutedMs = 0,
                    untilMs = null,
                    source = MuteSource.SETTINGS,
                ),
            ),
        )
        started()
        send(TestIncidents.opened(likely(1)))
        assertThat(post.shown).isEmpty()
        assertThat(log.kinds()).containsExactly("suppressed:muted")
    }

    @Test
    fun `a failing log, state store or poster never stops the pipeline`() = runTest {
        log.failInsert = IOException("disk full")
        stateStore.failSave = true
        val pipeline = started()
        send(TestIncidents.opened(likely(1)))
        assertThat(post.shown).hasSize(1)

        post.fail = IllegalStateException("system refused")
        send(TestIncidents.opened(likely(2, setOf(SIM_2))))

        log.failInsert = null
        stateStore.failSave = false
        post.fail = null
        clock.advanceMs(40 * MINUTE)
        send(TestIncidents.opened(likely(3, setOf(SIM_2))))
        assertThat((post.shown.last() as Decision.Post).incidentId.value).isEqualTo(3L)
        // The decision for incident 2 started the window of SIM 2. After 40 minutes it is over.
        assertThat((post.shown.last() as Decision.Post).kind).isEqualTo(NotificationKind.HEADS_UP)

        val counts = pipeline.counts.value
        assertThat(counts.decisions).isEqualTo(3L)
        assertThat(counts.logFailures).isEqualTo(2L)
        assertThat(counts.postFailures).isEqualTo(1L)
        assertThat(counts.stateFailures).isAtLeast(2L)
        assertThat(log.rows).hasSize(1)
    }

    @Test
    fun `an unreadable saved state starts empty`() = runTest {
        val broken = FakeStateStore(text = "not a state")
        started(broken)
        send(TestIncidents.opened(likely(1)))
        assertThat((post.shown.single() as Decision.Post).kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(broken.text).startsWith("v1")

        val failing = FakeStateStore().apply { failLoad = true }
        val pipeline = AlertPipeline(
            updates, settings, mutes, post, log, failing, { enabled }, clock, backgroundScope,
        )
        pipeline.onUpdate(TestIncidents.opened(likely(2, setOf(SIM_2))))
        assertThat(pipeline.counts.value.stateFailures).isEqualTo(1L)
        assertThat((post.shown.last() as Decision.Post).kind).isEqualTo(NotificationKind.HEADS_UP)
    }

    @Test
    fun `a pipeline starts once`() = runTest {
        val pipeline = started()
        assertThat(pipeline.start()).isNull()
    }

    @Test
    fun `the result of a blocked post does not mark the row delivered`() = runTest {
        started()
        post.result = PostResult.FAILED
        send(TestIncidents.opened(worth(1)))
        assertThat(log.rows.single().row.deliveredMs).isNull()
    }
}
