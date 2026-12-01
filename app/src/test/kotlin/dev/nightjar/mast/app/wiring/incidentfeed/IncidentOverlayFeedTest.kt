package dev.nightjar.mast.app.wiring.incidentfeed

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.AutoTrigger
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.triggers.incident.IncidentOverlays
import dev.nightjar.mast.policy.triggers.incident.ReactiveFeature
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IncidentOverlayFeedTest {

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    /** Test network 001-01 only. */
    private val cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256L)

    private fun finding(sim: SimSlot) = Finding(
        analyzerId = "lonesome_cell",
        analyzerVersion = 1,
        sim = sim,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.STRONG,
        incidentType = IncidentType.UNTRUSTED_TOWER,
        reason = "lonesome_cell",
        signalKey = "lonesome_cell",
        phenomenon = "test_phenomenon",
        tags = emptyList(),
        clusterKey = "cluster_1",
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        cellKey = cell,
        tsElapsedNs = 1_000L,
        tsEpochMs = NOW - 1_000L,
    )

    private fun incident(sims: Set<SimSlot> = setOf(sim0), open: Boolean = true) = Incident(
        id = IncidentId(1L),
        type = IncidentType.UNTRUSTED_TOWER,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = sims,
        cells = listOf(cell),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = NOW - 5_000L,
        endEpochMs = NOW - 1_000L,
        open = open,
        foldCount = 1,
        signals = sims.map { finding(it) },
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private class World {
        val overlays = IncidentOverlays()
        val states = HashMap<SimSlot, PolicyState>()
        val unreadable = HashSet<SimSlot>()
        var optedIn = true
        var updates: () -> Flow<IncidentUpdate> = { flowOf() }
        val resume = ResumeSignal()

        fun feed() = IncidentOverlayFeed(
            updates = { updates() },
            overlays = overlays,
            policy = { sim ->
                if (sim in unreadable) throw IllegalStateException("synthetic store failure")
                states[sim] ?: PolicyState(sim, Level.LOCKDOWN, updatedMs = NOW)
            },
            radioOffOptedIn = { optedIn },
            wallMs = { NOW },
            resume = resume,
        )
    }

    @Test
    fun `a new incident starts airplane mode when the user opted in and the level is lockdown`() = runTest {
        val world = World()
        world.feed().handle(IncidentUpdate(incident(), IncidentChange.OPENED))

        assertThat(world.overlays.active.value.map { it.feature }).containsExactly(ReactiveFeature.RADIO_OFF)
    }

    @Test
    fun `without the opt-in a new incident starts nothing`() = runTest {
        val world = World().apply { optedIn = false }
        world.feed().handle(IncidentUpdate(incident(), IncidentChange.OPENED))

        assertThat(world.overlays.active.value).isEmpty()
    }

    @Test
    fun `a level that cannot be read gives no plan`() = runTest {
        val world = World().apply { unreadable += sim0 }
        world.feed().handle(IncidentUpdate(incident(), IncidentChange.OPENED))

        assertThat(world.overlays.active.value).isEmpty()
    }

    @Test
    fun `the context maps the levels and the opt-in`() = runTest {
        val world = World()
        world.states[sim0] = PolicyState(sim0, Level.GUARD, updatedMs = NOW)
        world.states[sim1] = PolicyState(sim1, Level.WATCH, lockdown = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, NOW), updatedMs = NOW)
        world.states[SimSlot.DEVICE] = PolicyState(SimSlot.DEVICE, Level.GUARD, updatedMs = NOW)
        val feed = world.feed()

        val context = feed.context(incident(setOf(sim0, sim1)))
        assertThat(context.radioOffOptedIn).isTrue()
        assertThat(context.levels).containsExactly(SimSlot.DEVICE, Level.GUARD, sim0, Level.GUARD, sim1, Level.LOCKDOWN)
        assertThat(context.nowMs).isEqualTo(NOW)

        world.optedIn = false
        assertThat(feed.context(incident()).radioOffOptedIn).isFalse()
    }

    @Test
    fun `a device lockdown puts every SIM of the incident in lockdown`() = runTest {
        val world = World()
        world.states[SimSlot.DEVICE] =
            PolicyState(SimSlot.DEVICE, Level.GUARD, lockdown = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, NOW), updatedMs = NOW)

        val context = world.feed().context(incident(setOf(sim0, sim1)))
        assertThat(context.levels[sim0]).isEqualTo(Level.LOCKDOWN)
        assertThat(context.levels[sim1]).isEqualTo(Level.LOCKDOWN)
    }

    @Test
    fun `only the automatic radio kill switch override is an opt-in`() {
        val key = ReactiveFeature.RADIO_OFF.featureKey
        assertThat(IncidentOverlayFeed.radioOffOptIn(mapOf(key to FeatureValue.Auto(AutoTrigger.entries.first())))).isTrue()
        assertThat(IncidentOverlayFeed.radioOffOptIn(mapOf(key to FeatureValue.On))).isFalse()
        assertThat(IncidentOverlayFeed.radioOffOptIn(mapOf(key to FeatureValue.Off))).isFalse()
        assertThat(IncidentOverlayFeed.radioOffOptIn(emptyMap())).isFalse()
    }

    @Test
    fun `a closed incident goes to the overlays as back to normal and never fails`() = runTest {
        val world = World()
        val feed = world.feed()
        feed.handle(IncidentUpdate(incident(), IncidentChange.OPENED))
        feed.handle(IncidentUpdate(incident(open = false), IncidentChange.CLOSED, Verdict.LIKELY_ATTACK))

        assertThat(feed.failures).isEqualTo(0L)
    }

    @Test
    fun `a failing change stream is collected again at the next resume event`() = runTest {
        val world = World()
        var runs = 0
        world.updates = {
            runs += 1
            if (runs == 1) {
                flow { throw IllegalStateException("synthetic stream failure") }
            } else {
                flow {
                    emit(IncidentUpdate(incident(), IncidentChange.OPENED))
                    kotlinx.coroutines.awaitCancellation()
                }
            }
        }
        val feed = world.feed()
        feed.start(backgroundScope)
        runCurrent()
        assertThat(world.overlays.active.value).isEmpty()

        advanceTimeBy(3_600_000L)
        runCurrent()
        assertThat(runs).isEqualTo(1)

        world.resume.fire()
        runCurrent()
        assertThat(runs).isEqualTo(2)
        assertThat(world.overlays.active.value).isNotEmpty()
        assertThat(feed.failures).isEqualTo(1L)
    }

    private companion object {
        const val NOW: Long = 1_700_000_000_000L
    }
}
