package dev.nightjar.mast.dal.api.fakes

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeObservationProviderTest {
    private fun event(seq: Long, sim: Int = 0) = NormalizedEvent(seq = seq, sim = sim, ts_wall_ms = 1_000L + seq)

    private val config = ObservationConfig(maskSet = MaskSet.BASELINE)

    @Test
    fun eventsAreColdUntilStartThenScriptedThenAppendedInOrder() = runTest {
        val provider = FakeObservationProvider(events = listOf(event(1), event(2)))
        provider.events().test {
            expectNoEvents()
            provider.start(config)
            assertThat(awaitItem().seq).isEqualTo(1L)
            assertThat(awaitItem().seq).isEqualTo(2L)
            provider.append(event(3))
            assertThat(awaitItem().seq).isEqualTo(3L)
            provider.stop()
            awaitComplete()
        }
    }

    @Test
    fun configFiltersBySimAndFromSeqAndKeepsDeviceWideEvents() = runTest {
        val provider = FakeObservationProvider(
            events = listOf(
                event(1, sim = 0),
                event(2, sim = 1),
                event(3, sim = -1),
                event(4, sim = 1),
                event(5, sim = 0),
            ),
        )
        provider.events().test {
            provider.start(config.copy(sims = setOf(SimSlot(1)), fromSeq = 3L))
            assertThat(awaitItem().seq).isEqualTo(3L)
            assertThat(awaitItem().seq).isEqualTo(4L)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun restartEndsTheOldCollectorsAndAStartedProviderServesNewOnes() = runTest {
        val provider = FakeObservationProvider(events = listOf(event(1)))
        provider.events().test {
            provider.start(config)
            assertThat(awaitItem().seq).isEqualTo(1L)
            provider.start(config.copy(fromSeq = 5L))
            awaitComplete()
        }
        assertThat(provider.activeConfig?.fromSeq).isEqualTo(5L)
        provider.append(event(6))
        provider.events().test {
            assertThat(awaitItem().seq).isEqualTo(6L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun everyCollectorReceivesTheSameEvents() = runTest {
        val provider = FakeObservationProvider(events = listOf(event(1), event(2)))
        provider.start(config)
        val first = mutableListOf<Long>()
        val second = mutableListOf<Long>()
        provider.events().test {
            first += awaitItem().seq
            first += awaitItem().seq
            cancelAndIgnoreRemainingEvents()
        }
        provider.events().test {
            second += awaitItem().seq
            second += awaitItem().seq
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(first).containsExactly(1L, 2L).inOrder()
        assertThat(second).isEqualTo(first)
    }

    @Test
    fun healthFollowsStartStopAndDeliveries() = runTest {
        val provider = FakeObservationProvider(events = listOf(event(1)))
        assertThat(provider.health.value).isEqualTo(ProviderHealth.STOPPED)
        provider.start(config)
        assertThat(provider.health.value.state).isEqualTo(ProviderHealth.State.RUNNING)
        provider.events().test {
            awaitItem()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(provider.health.value.eventsDelivered).isEqualTo(1L)
        assertThat(provider.health.value.lastEventWallMs).isEqualTo(1_001L)
        provider.stop()
        assertThat(provider.health.value).isEqualTo(ProviderHealth.STOPPED)
        assertThat(provider.activeConfig).isNull()
    }

    @Test
    fun stopWhenStoppedIsHarmless() = runTest {
        val provider = FakeObservationProvider()
        provider.stop()
        assertThat(provider.health.value).isEqualTo(ProviderHealth.STOPPED)
        assertThat(provider.callLog.methods()).containsExactly("stop")
    }

    @Test
    fun probeReturnsTheScriptedMapAndRecordsTheContext() = runTest {
        val id = CapabilityId("obs.cell.serving")
        val available = Availability(AvailabilityStatus.AVAILABLE, "reason_ok", null, AvailabilityConfidence.PROBED)
        val provider = FakeObservationProvider(probeResult = mapOf(id to available))
        val ctx = ProbeContext(installLevel = InstallLevel.L1, sims = listOf(SimSlot(0)), profile = null)
        assertThat(provider.probe(ctx)).containsExactly(id, available)
        assertThat(provider.callLog.callsTo("probe").single().args).containsExactly(ctx)
    }

    @Test
    fun faultsMakeProbeAndStartThrowAndStartFailureSetsHealth() = runTest {
        val provider = FakeObservationProvider()
        val ctx = ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null)
        provider.faults.failNext("probe", FakeFault.Timeout)
        provider.faults.failNext("start", FakeFault.Unavailable)
        assertFailsWith<FakeFaultException> { provider.probe(ctx) }
        assertFailsWith<FakeFaultException> { provider.start(config) }
        assertThat(provider.health.value.state).isEqualTo(ProviderHealth.State.FAILED)
        assertThat(provider.health.value.reasonKey).isEqualTo(FakeObservationProvider.FAULT_REASON_KEY)
        assertThat(provider.activeConfig).isNull()
        provider.start(config)
        assertThat(provider.health.value.state).isEqualTo(ProviderHealth.State.RUNNING)
    }

    @Test
    fun setHealthOverridesTheHealth() {
        val provider = FakeObservationProvider()
        val degraded = ProviderHealth(ProviderHealth.State.DEGRADED, reasonKey = "reason_source_lost")
        provider.setHealth(degraded)
        assertThat(provider.health.value).isEqualTo(degraded)
    }
}
