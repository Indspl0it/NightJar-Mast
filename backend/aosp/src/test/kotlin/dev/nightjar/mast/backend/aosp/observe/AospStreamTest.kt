package dev.nightjar.mast.backend.aosp.observe

import dev.nightjar.mast.backend.aosp.sim.FakeIdentityStore
import dev.nightjar.mast.backend.aosp.sim.FakeSimStateSource
import dev.nightjar.mast.backend.aosp.sim.SimChangeCollector
import dev.nightjar.mast.backend.aosp.sim.SimRead
import dev.nightjar.mast.backend.aosp.sim.TestIccidHasher
import dev.nightjar.mast.backend.aosp.sim.TestIccids
import dev.nightjar.mast.backend.aosp.sim.absent
import dev.nightjar.mast.backend.aosp.sim.present
import dev.nightjar.mast.backend.aosp.sim.slots
import dev.nightjar.mast.backend.aosp.telephony.TelephonyCollector
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AospStreamTest {

    @Test
    fun telephonyStatesMapToConditions() {
        assertEquals(StreamCondition.OK, telephonyCondition(TelephonyCollector.State.STOPPED))
        assertEquals(StreamCondition.OK, telephonyCondition(TelephonyCollector.State.STARTING))
        assertEquals(StreamCondition.OK, telephonyCondition(TelephonyCollector.State.RUNNING))
        assertEquals(StreamCondition.DEGRADED, telephonyCondition(TelephonyCollector.State.DEGRADED))
        assertEquals(StreamCondition.UNAVAILABLE, telephonyCondition(TelephonyCollector.State.UNAVAILABLE))
    }

    @Test
    fun simStatesMapToConditions() {
        assertEquals(StreamCondition.OK, simCondition(SimChangeCollector.Status.RUNNING, identityStoreFailed = false))
        assertEquals(StreamCondition.DEGRADED, simCondition(SimChangeCollector.Status.RUNNING, identityStoreFailed = true))
        assertEquals(StreamCondition.DEGRADED, simCondition(SimChangeCollector.Status.NO_TRIGGERS, identityStoreFailed = false))
        assertEquals(StreamCondition.DEGRADED, simCondition(SimChangeCollector.Status.READ_FAILED, identityStoreFailed = false))
        assertEquals(
            StreamCondition.UNAVAILABLE,
            simCondition(SimChangeCollector.Status.PERMISSION_DENIED, identityStoreFailed = false),
        )
    }

    @Test
    fun simReadsMapToAvailability() {
        assertEquals(AvailabilityStatus.AVAILABLE, simAvailability(slots(present(0))).status)
        assertEquals(AvailabilityStatus.AVAILABLE, simAvailability(slots(absent(0), absent(1))).status, "A card can be inserted later")
        assertEquals(AvailabilityStatus.UNAVAILABLE, simAvailability(SimRead.Slots(emptyList())).status)
        assertEquals(AvailabilityStatus.NEEDS_PERMISSION, simAvailability(SimRead.PermissionDenied).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, simAvailability(SimRead.Failed("binder")).status)
    }

    @Test
    fun simProbeResultHoldsNoIccid() = runTest {
        val source = FakeSimStateSource(slots(present(0, iccid = TestIccids.FIRST), present(1, iccid = TestIccids.SECOND)))
        val stream = SimStream(collector(source), source, UnconfinedTestDispatcher(testScheduler))

        val result = stream.probe()

        assertEquals(setOf(SimStream.SIM_IDENTITY), result.keys)
        val text = result.toString()
        assertFalse(text.contains(TestIccids.FIRST))
        assertFalse(text.contains(TestIccids.SECOND))
    }

    @Test
    fun simStreamConditionFollowsTheCollector() = runTest {
        val source = FakeSimStateSource(slots(present(0)))
        val stream = SimStream(collector(source), source, UnconfinedTestDispatcher(testScheduler))

        assertEquals(StreamCondition.OK, stream.condition.first())
        assertEquals(0L, stream.dropped)
    }

    @Test
    fun simIdentityIsACatalogCapability() {
        assertTrue(SimStream.SIM_IDENTITY in CapabilityCatalog)
    }

    @Test
    fun hookFreeStreamPassesTheStartTimeAndTheDropCount() = runTest {
        val seen = mutableListOf<Long>()
        var drops = 3L
        val stream = HookFreeStream(
            name = "cb",
            capability = SimStream.SIM_IDENTITY,
            probeCall = { emptyMap() },
            eventsCall = { since -> seen += since; emptyFlow() },
            droppedCount = { drops },
        )

        stream.events(1_234L).toList()
        drops = 4L

        assertEquals(listOf(1_234L), seen)
        assertEquals(4L, stream.dropped)
        assertEquals(listOf(StreamCondition.OK), stream.condition.toList())
    }

    private fun kotlinx.coroutines.test.TestScope.collector(source: FakeSimStateSource): SimChangeCollector =
        SimChangeCollector(
            source = source,
            hasher = TestIccidHasher(),
            identityStore = FakeIdentityStore(),
            readDispatcher = UnconfinedTestDispatcher(testScheduler),
            nextSeq = { 1L },
            elapsedRealtimeNanos = { 1L },
            wallClockMillis = { 2L },
        )
}
