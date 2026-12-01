package dev.nightjar.mast.app.wiring.alerts

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.content.AlertContentBuilder
import dev.nightjar.mast.alerts.content.AlertLevel
import dev.nightjar.mast.alerts.content.AnalyzerTexts
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.SuppressedReason
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test

class PosterNotifierTest {

    /** Test network 001-01 only. */
    private val cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256L)

    private fun incident(id: Long, verdict: Verdict = Verdict.LIKELY_ATTACK, open: Boolean = true) = Incident(
        id = IncidentId(id),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(SimSlot(0), SimSlot(1)),
        cells = listOf(cell),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = NOW - 5_000L,
        endEpochMs = NOW - 1_000L,
        open = open,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private fun request(id: Long, verdict: Verdict = Verdict.LIKELY_ATTACK, quiet: Boolean = false) = AlertRequest(
        incidentId = IncidentId(id),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = verdict,
        sim = SimSlot(0),
        openedMs = NOW,
        quiet = quiet,
    )

    private class Fallback : Notifier {
        val posts = mutableListOf<AlertRequest>()
        val resolved = mutableListOf<IncidentId>()
        val cancelled = mutableListOf<IncidentId>()

        override suspend fun post(alert: AlertRequest) {
            posts += alert
        }

        override suspend fun resolve(incidentId: IncidentId) {
            resolved += incidentId
        }

        override suspend fun cancel(incidentId: IncidentId) {
            cancelled += incidentId
        }
    }

    private class World {
        val stored = HashMap<Long, Incident>()
        val decisions = mutableListOf<Decision>()
        val removed = mutableListOf<IncidentId>()
        val fallback = Fallback()
        var result = PostResult.POSTED
        var storeFails = false
        var contentFails = false

        fun notifier() = PosterNotifier(
            poster = { decision, _, _ -> decisions += decision; result },
            removePost = { removed += it },
            incident = { id ->
                if (storeFails) throw IllegalStateException("synthetic store failure")
                stored[id.value]
            },
            content = { incident, now ->
                if (contentFails) throw IllegalStateException("synthetic content failure")
                content(incident, now)
            },
            fallback = fallback,
            wallMs = { NOW },
        )
    }

    @Test
    fun `a threat in the normal state is a heads-up for every SIM of the incident`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)

        world.notifier().post(request(1L))

        val post = world.decisions.single() as Decision.Post
        assertThat(post.kind).isEqualTo(NotificationKind.HEADS_UP)
        assertThat(post.channel).isEqualTo(AlertChannelId.LIKELY)
        assertThat(post.sims).containsExactly(SimSlot(0), SimSlot(1))
        assertThat(world.fallback.posts).isEmpty()
    }

    @Test
    fun `a quiet threat is silent with the rate limit reason`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)

        world.notifier().post(request(1L, quiet = true))

        val post = world.decisions.single() as Decision.Post
        assertThat(post.kind).isEqualTo(NotificationKind.SILENT)
        assertThat(post.channel).isEqualTo(AlertChannelId.WORTH)
        assertThat(post.reason).isEqualTo(SuppressedReason.RATE_LIMIT)
    }

    @Test
    fun `a suspicious alert is silent with no reason`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L, Verdict.WORTH_A_LOOK)

        world.notifier().post(request(1L, Verdict.WORTH_A_LOOK, quiet = true))

        val post = world.decisions.single() as Decision.Post
        assertThat(post.kind).isEqualTo(NotificationKind.SILENT)
        assertThat(post.reason).isNull()
    }

    @Test
    fun `info requests, missing incidents and failed builds or posts use the fallback only`() = runTest {
        val world = World()
        val notifier = world.notifier()

        notifier.post(request(1L, Verdict.INFO))
        notifier.post(request(2L))
        world.stored[3L] = incident(3L)
        world.contentFails = true
        notifier.post(request(3L))
        world.contentFails = false
        world.result = PostResult.FAILED
        notifier.post(request(3L))
        world.storeFails = true
        notifier.post(request(3L))

        assertThat(world.fallback.posts.map { it.incidentId.value }).containsExactly(1L, 2L, 3L, 3L, 3L).inOrder()
        // Only the failed post reached the poster, and it posted nothing.
        assertThat(world.decisions).hasSize(1)
    }

    @Test
    fun `a blocked channel posts nothing through either path`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)
        world.result = PostResult.BLOCKED

        world.notifier().post(request(1L))

        assertThat(world.decisions).hasSize(1)
        assertThat(world.fallback.posts).isEmpty()
    }

    @Test
    fun `resolve replaces a poster alert with back to normal`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)
        val notifier = world.notifier()
        notifier.post(request(1L))
        world.stored[1L] = incident(1L, open = false)

        notifier.resolve(IncidentId(1L))

        val back = world.decisions.last() as Decision.BackToNormal
        assertThat(back.sims).containsExactly(SimSlot(0), SimSlot(1))
        assertThat(world.fallback.resolved).isEmpty()
    }

    @Test
    fun `resolve of an alert the poster did not post goes to the fallback`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)

        world.notifier().resolve(IncidentId(1L))

        assertThat(world.decisions).isEmpty()
        assertThat(world.fallback.resolved).containsExactly(IncidentId(1L))
    }

    @Test
    fun `resolve removes the alert when the incident cannot be read`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)
        val notifier = world.notifier()
        notifier.post(request(1L))
        world.storeFails = true

        notifier.resolve(IncidentId(1L))

        assertThat(world.removed).containsExactly(IncidentId(1L))
        assertThat(world.decisions).hasSize(1)
    }

    @Test
    fun `cancel removes the alert through both paths`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)
        val notifier = world.notifier()
        notifier.post(request(1L))

        notifier.cancel(IncidentId(1L))
        notifier.resolve(IncidentId(1L))

        assertThat(world.removed).containsExactly(IncidentId(1L))
        assertThat(world.fallback.cancelled).containsExactly(IncidentId(1L))
        // After a cancel the poster no longer owns the alert.
        assertThat(world.fallback.resolved).containsExactly(IncidentId(1L))
    }

    @Test
    fun `a poster that throws counts as a failed post`() = runTest {
        val world = World()
        world.stored[1L] = incident(1L)
        val notifier = PosterNotifier(
            poster = { _, _, _ -> throw IllegalStateException("synthetic poster failure") },
            removePost = {},
            incident = { world.stored[it.value] },
            content = { incident, now -> content(incident, now) },
            fallback = world.fallback,
            wallMs = { NOW },
        )

        notifier.post(request(1L))

        assertThat(world.fallback.posts).hasSize(1)
    }

    private companion object {
        const val NOW: Long = 1_700_000_000_000L

        fun content(incident: Incident, now: Long): AlertContent =
            AlertContentBuilder(AnalyzerTexts { null }).build(incident, tower = null, nowMs = now, level = AlertLevel.GLANCE)
    }
}
