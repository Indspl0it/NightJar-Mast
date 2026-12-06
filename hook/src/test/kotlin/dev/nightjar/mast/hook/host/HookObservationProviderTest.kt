package dev.nightjar.mast.hook.host

import app.cash.turbine.test
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class HookObservationProviderTest {
    private val hub = HookHub(SinkCallerPolicy(FakePeerIdentity.standard()), FakeNanos())
    private val provider = HookObservationProvider(hub) { 42L }

    private fun config(fromSeq: Long? = null, sims: Set<SimSlot> = emptySet()) =
        ObservationConfig(maskSet = MaskSet.BASELINE, sims = sims, fromSeq = fromSeq)

    private fun registerPhone(): FakeControl {
        val control = FakeControl()
        hub.register(PHONE_UID, control, HookObservationProvider.PHONE_PROCESS, arrayOf("emergency_observe"))
        return control
    }

    @Test
    fun anInstalledHookSuppliesItsCapabilityAndAHookThatDidNotInstallDoesNot() = runTest {
        val nfw = HookCapabilities.NFW_LOCATION
        val ctx = ProbeContext(installLevel = InstallLevel.L3, sims = emptyList(), profile = null, timeout = kotlin.time.Duration.parse("5s"))

        assertTrue(nfw !in provider.probe(ctx))

        hub.register(SYSTEM_UID, FakeControl(), "system_server", arrayOf("aosp_nfw_location"))
        val claim = provider.probe(ctx)[nfw]
        assertEquals(AvailabilityStatus.AVAILABLE, claim?.status)
        assertTrue(nfw in provider.meta.provides)

        // A hook that is not in the table supplies no capability.
        assertTrue(HookCapabilities.of(listOf("oplus_keylog", "process_ready")).isEmpty())
    }

    @Test
    fun eventsFromTheHubArriveNumberedFromTheConfig() = runTest {
        registerPhone()
        provider.start(config(fromSeq = 100))
        provider.events().test {
            hub.onEvent(PHONE_UID, 1, hookEvent(sim = 0, seq = 7).bytes())
            hub.onEvent(PHONE_UID, 2, hookEvent(sim = 1, seq = 7).bytes())
            assertEquals(100L, awaitItem().seq)
            val second = awaitItem()
            assertEquals(101L, second.seq)
            assertEquals(1, second.sim)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun eventsBeforeStartAreNotKept() = runTest {
        registerPhone()
        hub.onEvent(PHONE_UID, 1, hookEvent().bytes())
        provider.start(config())
        provider.events().test {
            hub.onEvent(PHONE_UID, 2, hookEvent().bytes())
            assertEquals(1L, awaitItem().seq)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun simFilterKeepsDeviceWideEvents() = runTest {
        provider.start(config(sims = setOf(SimSlot(1))))
        provider.events().test {
            provider.offer(hookEvent(sim = 0))
            provider.offer(hookEvent(sim = 1))
            provider.offer(hookEvent(sim = SimSlot.DEVICE.index))
            assertEquals(1, awaitItem().sim)
            assertEquals(SimSlot.DEVICE.index, awaitItem().sim)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aSlowCollectorNeverReadsTheNextRunAndItsLostEventsAreCounted() = runTest {
        registerPhone()
        provider.start(config())
        val gate = CompletableDeferred<Unit>()
        val seen = mutableListOf<Long>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            provider.events().collect { event ->
                seen += event.seq
                gate.await()
            }
        }
        // The collector holds the first event. The buffer fills, and the last events are lost.
        repeat(HookObservationProvider.BUFFER_EVENTS + 3) { provider.offer(hookEvent()) }
        assertTrue(provider.health.value.eventsDropped >= 2, "lost events are counted")

        // A new run starts while the buffer is full: its end marker for the old run is lost too.
        provider.start(config())
        gate.complete(Unit)
        provider.offer(hookEvent())
        advanceUntilIdle()

        assertTrue(job.isCompleted, "the first event of the new run ends the old collector")
        assertEquals((1L..seen.size.toLong()).toList(), seen, "no repeated sequence numbers")
        assertTrue(seen.size <= HookObservationProvider.BUFFER_EVENTS + 1)
    }

    @Test
    fun stopEndsTheStream() = runTest {
        provider.start(config())
        provider.events().test {
            provider.stop()
            awaitComplete()
        }
        assertEquals(ProviderHealth.STOPPED, provider.health.value)
    }

    @Test
    fun secondStartEndsTheOpenStream() = runTest {
        provider.start(config())
        provider.events().test {
            provider.start(config())
            awaitComplete()
        }
    }

    @Test
    fun healthFollowsTheRegisteredProcesses() = runTest {
        provider.start(config())
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, provider.health.value.reasonKey)
        val control = registerPhone()
        hub.onEventsDropped(PHONE_UID, 3)
        provider.offer(hookEvent())
        val health = provider.health.value
        assertEquals(ProviderHealth.State.RUNNING, health.state)
        assertEquals(1L, health.eventsDelivered)
        assertEquals(3L, health.eventsDropped)
        assertEquals(42L, health.lastEventWallMs)
        control.die()
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
    }

    @Test
    fun probeReportsTheLsposedCapability() = runTest {
        val l3 = ProbeContext(installLevel = InstallLevel.L3, sims = emptyList(), profile = null)
        val l1 = ProbeContext(installLevel = InstallLevel.L1, sims = emptyList(), profile = null)
        val key = HookObservationProvider.LSPOSED_PHONE
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, provider.probe(l1).getValue(key).status)
        assertEquals(AvailabilityStatus.UNAVAILABLE, provider.probe(l3).getValue(key).status)
        assertEquals(CapabilityReasons.NEEDS_LSPOSED, provider.probe(l3).getValue(key).reasonKey)
        registerPhone()
        assertEquals(AvailabilityStatus.AVAILABLE, provider.probe(l3).getValue(key).status)
    }

    @Test
    fun metaNamesTheBackend() {
        assertEquals("hook", provider.backendId)
        assertEquals("hook_observation", provider.meta.id)
    }
}
