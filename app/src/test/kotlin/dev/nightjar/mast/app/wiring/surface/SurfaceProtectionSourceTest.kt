package dev.nightjar.mast.app.wiring.surface

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.alerts.state.ProtectionState
import dev.nightjar.mast.alerts.state.ProtectionStateAggregator
import dev.nightjar.mast.alerts.state.ProtectionSubtitle
import dev.nightjar.mast.alerts.state.SimRow
import dev.nightjar.mast.alerts.state.VerdictShape
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.model.SimInfo
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.SurfaceSubtitle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SurfaceProtectionSourceTest {

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private fun row(sim: SimSlot, netType: NetType? = NetType.NET_TYPE_LTE, verdict: Verdict? = null) =
        SimRow(sim, ProtectionStateAggregator.chip(sim), netType, verdict, Level.GUARD)

    private fun state(
        shape: VerdictShape = VerdictShape.CIRCLE,
        verdict: Verdict? = null,
        sims: List<SimRow> = listOf(row(sim0)),
    ) = ProtectionState(
        verdict = verdict,
        verdictKnown = shape != VerdictShape.UNKNOWN,
        shape = shape,
        level = Level.GUARD,
        tier = Tier.entries.first(),
        lockdown = false,
        monitoring = true,
        health = MonitoringState.LIVE,
        subtitle = ProtectionSubtitle.LEVEL_AND_TIER,
        sims = sims,
    )

    private class TestBus : EventBus {
        val flow = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)

        override suspend fun publish(events: List<NormalizedEvent>) = events.forEach { flow.emit(it) }

        override fun tryPublish(event: NormalizedEvent): Boolean = flow.tryEmit(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flow.filter { filter.matches(it) }

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private fun netTypeEvent(sim: Int, to: NetType, domain: NetTypeChanged.Domain = NetTypeChanged.Domain.DOMAIN_DATA) =
        NormalizedEvent(sim = sim, net_type_changed = NetTypeChanged(to_net_type = to, domain = domain))

    private fun cellEvent(sim: Int, band: String, serving: Boolean = true, ntn: Boolean = false) =
        NormalizedEvent(
            sim = sim,
            cell_observed = CellObserved(cell = CellKey(band = band, ntn = ntn), serving = serving),
        )

    @Test
    fun `the band and the check time reach the surface state`() {
        val mapped = SurfaceProtectionSource.map(
            state(sims = listOf(row(sim0), row(sim1))),
            bands = mapOf(sim0 to "n78"),
            checkedAtMillis = 123_000L,
        )

        assertThat(mapped.checkedAtMillis).isEqualTo(123_000L)
        assertThat(mapped.simsInOrder.map { it.band }).containsExactly("n78", null).inOrder()
    }

    @Test
    fun `serving bands follow the serving cell of each SIM and skip the rest`() = runTest {
        val bus = TestBus()
        SurfaceProtectionSource.servingBands(bus).test {
            assertThat(awaitItem()).isEmpty()
            bus.flow.emit(cellEvent(0, "n78"))
            assertThat(awaitItem()).containsExactly(sim0, "n78")
            // A neighbour cell, a blank band, a satellite cell and a device-wide event are skipped.
            bus.flow.emit(cellEvent(0, "B3", serving = false))
            bus.flow.emit(cellEvent(0, "  "))
            bus.flow.emit(cellEvent(0, "NTN", ntn = true))
            bus.flow.emit(cellEvent(-1, "B1"))
            bus.flow.emit(cellEvent(1, " B3 "))
            assertThat(awaitItem()).containsExactly(sim0, "n78", sim1, "B3")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the source stamps each state with the clock and joins the bands`() = runTest {
        val resume = ResumeSignal()
        val bands = MutableSharedFlow<Map<SimSlot, String>>(replay = 1)
        bands.tryEmit(mapOf(sim0 to "n78"))
        val source = SurfaceProtectionSource(
            states = { flow { emit(state()) } },
            scope = backgroundScope,
            resume = resume,
            bands = { bands },
            now = { 777_000L },
        )
        source.states().test {
            assertThat(awaitItem()).isEqualTo(SurfaceProtectionSource.UNKNOWN)
            // The state shows at once without bands; the band joins on the next item.
            var shown = awaitItem()
            if (shown.sims.single().band == null) shown = awaitItem()
            assertThat(shown.checkedAtMillis).isEqualTo(777_000L)
            assertThat(shown.sims.single().band).isEqualTo("n78")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `each protection state field maps to the surface`() {
        val mapped = SurfaceProtectionSource.map(
            state(VerdictShape.BURST, Verdict.LIKELY_ATTACK, listOf(row(sim1, verdict = Verdict.LIKELY_ATTACK), row(sim0))),
        )
        assertThat(mapped.shape).isEqualTo(SurfaceShape.BURST)
        assertThat(mapped.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(mapped.level).isEqualTo(Level.GUARD)
        assertThat(mapped.monitoring).isTrue()
        assertThat(mapped.health).isEqualTo(MonitoringState.LIVE)
        assertThat(mapped.subtitle).isEqualTo(SurfaceSubtitle.LEVEL_AND_TIER)
        assertThat(mapped.simsInOrder.map { it.sim }).containsExactly(sim0, sim1).inOrder()
        assertThat(mapped.simsInOrder[1].verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun `an unspecified network type, a device row and a duplicate SIM are cleaned`() {
        val mapped = SurfaceProtectionSource.map(
            state(sims = listOf(row(sim0, NetType.NET_TYPE_UNSPECIFIED), row(sim0), row(SimSlot.DEVICE))),
        )
        assertThat(mapped.sims).hasSize(1)
        assertThat(mapped.sims.single().netType).isNull()
    }

    @Test
    fun `a state that the surface refuses maps to not known, never to safe`() {
        val mapped = SurfaceProtectionSource.map(state(VerdictShape.CIRCLE, Verdict.LIKELY_ATTACK))
        assertThat(mapped).isEqualTo(SurfaceProtectionSource.UNKNOWN)
        assertThat(mapped.shape).isEqualTo(SurfaceShape.UNKNOWN)
        assertThat(mapped.monitoring).isNull()
    }

    @Test
    fun `the surface starts not known, then follows the state, and collects a failing flow again at the next resume event`() = runTest {
        var runs = 0
        val resume = ResumeSignal()
        val live = MutableSharedFlow<ProtectionState>(replay = 1)
        val source = SurfaceProtectionSource(
            states = {
                runs += 1
                if (runs == 1) flow { throw IllegalStateException("synthetic failure") } else live
            },
            scope = backgroundScope,
            resume = resume,
        )
        source.states().test {
            assertThat(awaitItem()).isEqualTo(SurfaceProtectionSource.UNKNOWN)
            advanceTimeBy(3_600_000L)
            runCurrent()
            assertThat(runs).isEqualTo(1)
            resume.fire()
            runCurrent()
            live.emit(state())
            assertThat(awaitItem().shape).isEqualTo(SurfaceShape.CIRCLE)
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(runs).isEqualTo(2)
    }

    @Test
    fun `sim statuses keep present SIMs with their network type`() {
        val slots = listOf(
            SimInfo(slot = sim0, present = true, iccidHash = null, imsiHash = null, esim = false),
            SimInfo(slot = sim1, present = false, iccidHash = null, imsiHash = null, esim = false),
        )
        val statuses = SurfaceProtectionSource.simStatuses(slots, mapOf(sim0 to NetType.NET_TYPE_NR_SA))
        assertThat(statuses.map { it.sim }).containsExactly(sim0)
        assertThat(statuses.single().netType).isEqualTo(NetType.NET_TYPE_NR_SA)
    }

    @Test
    fun `network types follow the data changes of each SIM`() = runTest {
        val bus = TestBus()
        SurfaceProtectionSource.netTypes(bus).test {
            assertThat(awaitItem()).isEmpty()
            bus.flow.emit(netTypeEvent(0, NetType.NET_TYPE_LTE))
            assertThat(awaitItem()).containsExactly(sim0, NetType.NET_TYPE_LTE)
            // Voice-only, unspecified and device-wide changes are skipped.
            bus.flow.emit(netTypeEvent(0, NetType.NET_TYPE_GSM, NetTypeChanged.Domain.DOMAIN_VOICE))
            bus.flow.emit(netTypeEvent(0, NetType.NET_TYPE_UNSPECIFIED))
            bus.flow.emit(netTypeEvent(-1, NetType.NET_TYPE_GSM))
            bus.flow.emit(netTypeEvent(1, NetType.NET_TYPE_GSM))
            assertThat(awaitItem()).containsExactly(sim0, NetType.NET_TYPE_LTE, sim1, NetType.NET_TYPE_GSM)
            cancelAndIgnoreRemainingEvents()
        }
    }
}
