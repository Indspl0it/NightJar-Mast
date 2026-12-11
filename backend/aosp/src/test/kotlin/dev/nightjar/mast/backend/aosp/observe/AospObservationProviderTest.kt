package dev.nightjar.mast.backend.aosp.observe

import app.cash.turbine.test
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.model.ProviderHealth
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class AospObservationProviderTest {

    private val cell = CapabilityId("obs.cell.serving")
    private val sim = CapabilityId("obs.sim.identity")
    private val stk = CapabilityId("obs.carrier.privileges")

    private val telephony = FakeStream("telephony", setOf(cell))
    private val simStream = FakeStream("sim", setOf(sim))
    private val stkStream = FakeStream("stk", setOf(stk))

    private fun provider(
        streams: List<AospStream> = listOf(telephony, simStream, stkStream),
        sequences: SourceSequences = SourceSequences(setOf(Source.SOURCE_FW)),
        restartSignal: Flow<Unit> = emptyFlow(),
    ) = AospObservationProvider(streams, sequences, wallMillis = { 50_000L }, restartSignal = restartSignal)

    private fun ctx(timeout: Duration = 10.seconds) =
        ProbeContext(installLevel = InstallLevel.L1, sims = listOf(SimSlot(0), SimSlot(1)), profile = null, timeout = timeout)

    private val baseline = ObservationConfig(maskSet = MaskSet.BASELINE)

    private fun TestScope.collect(provider: AospObservationProvider): MutableList<NormalizedEvent> {
        val got = mutableListOf<NormalizedEvent>()
        backgroundScope.launch { provider.events().collect { got += it } }
        testScheduler.runCurrent()
        return got
    }

    @Test
    fun probeReportsEveryCapabilityAndProvidesListsOnlyTheWorkingCollectors() = runTest {
        stkStream.probeCall = { mapOf(stk to needsLsposed()) }
        simStream.probeCall = { mapOf(sim to needsPermission()) }
        val provider = provider()

        val result = provider.probe(ctx())

        assertEquals(setOf(cell, sim, stk), result.keys)
        assertEquals(AvailabilityStatus.NEEDS_INSTALL, result.getValue(stk).status)
        assertEquals(setOf(cell), provider.provides())
    }

    @Test
    fun providesIsEmptyBeforeTheFirstProbe() {
        assertEquals(emptySet(), provider().provides())
    }

    @Test
    fun probeThatNeverAnswersIsNotVerified() = runTest {
        telephony.probeCall = { awaitCancellation() }
        val provider = provider()

        val result = provider.probe(ctx(timeout = 2.seconds))

        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(cell).status)
        assertEquals(CapabilityReasons.UNVERIFIED, result.getValue(cell).reasonKey)
        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(sim).status)
        assertEquals(setOf(sim, stk), provider.provides())
    }

    @Test
    fun probeThatFailsIsNotVerified() = runTest {
        simStream.probeCall = { throw SecurityException("denied") }

        val result = provider().probe(ctx())

        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(sim).status)
    }

    @Test
    fun zeroProbeTimeoutGivesNotVerifiedForAll() = runTest {
        val result = provider().probe(ctx(timeout = Duration.ZERO))

        assertTrue(result.values.all { it.status == AvailabilityStatus.UNVERIFIED })
    }

    @Test
    fun probeFillsMissingCapabilitiesAndDropsForeignOnes() = runTest {
        val neighbours = CapabilityId("obs.cell.neighbours")
        val two = FakeStream("telephony", setOf(cell, neighbours))
        two.probeCall = { mapOf(cell to available(), stk to available()) }

        val result = provider(streams = listOf(two)).probe(ctx())

        assertEquals(setOf(cell, neighbours), result.keys)
        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(neighbours).status)
    }

    @Test
    fun eventsEmitNothingBeforeStartThenEveryCollectorPublishesThroughOneFlow() = runTest {
        val provider = provider()
        provider.events().test {
            telephony.send(event(1))
            expectNoEvents()
            assertEquals(0, telephony.open)

            provider.start(baseline)
            telephony.send(event(2, sim = 0))
            simStream.send(event(3, sim = 1))
            stkStream.send(event(4, sim = -1))

            assertEquals(setOf(1L, 2L, 3L, 4L), setOf(awaitItem().seq, awaitItem().seq, awaitItem().seq, awaitItem().seq))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun collectorThatNeedsLsposedOrIsUnavailableDoesNotRun() = runTest {
        stkStream.probeCall = { mapOf(stk to needsLsposed()) }
        simStream.probeCall = { mapOf(sim to needsPermission()) }
        val provider = provider()
        collect(provider)

        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(1, telephony.open)
        assertEquals(1, simStream.open, "A missing permission can come later, so the collector runs")
        assertEquals(0, stkStream.open)
        assertEquals(ProviderHealth.State.RUNNING, provider.health.value.state)
    }

    @Test
    fun startWithoutAProbeProbesFirst() = runTest {
        val provider = provider()
        collect(provider)

        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(1, telephony.probes)
        assertEquals(setOf(cell, sim, stk), provider.provides())
    }

    @Test
    fun startRunsOnlyTheCollectorsOfTheRequestedCapabilities() = runTest {
        val provider = provider()
        collect(provider)

        provider.start(baseline.copy(streams = setOf(sim)))
        testScheduler.runCurrent()

        assertEquals(listOf(0, 1, 0), listOf(telephony.open, simStream.open, stkStream.open))
    }

    @Test
    fun simFilterKeepsTheRequestedSimsAndDeviceEvents() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline.copy(sims = setOf(SimSlot(1))))
        testScheduler.runCurrent()

        telephony.send(event(1, sim = 0))
        telephony.send(event(2, sim = 1))
        stkStream.send(event(3, sim = -1))
        testScheduler.runCurrent()

        assertEquals(listOf(2L, 3L), got.map { it.seq }.sorted())
    }

    @Test
    fun failingCollectorWaitsForARestartSignalThenStartsAndTheOthersContinue() = runTest {
        telephony.eventsCall = { flow { throw IllegalStateException("broken") } }
        val signal = MutableSharedFlow<Unit>()
        val provider = provider(restartSignal = signal)
        val got = collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
        // No timer: time alone never starts the collector again.
        testScheduler.advanceTimeBy(3_600_000)
        testScheduler.runCurrent()
        assertEquals(1, telephony.sinceValues.size, "One start, no restart without a signal")

        signal.emit(Unit)
        testScheduler.runCurrent()

        assertEquals(2, telephony.sinceValues.size, "One start and one restart after the signal")
        simStream.send(event(7, sim = 1))
        testScheduler.runCurrent()
        assertEquals(listOf(7L), got.map { it.seq })
    }

    @Test
    fun providerFailsWhenEveryCollectorFailed() = runTest {
        val only = FakeStream("telephony", setOf(cell))
        only.eventsCall = { flow { throw IllegalStateException("broken") } }
        val provider = provider(streams = listOf(only))
        collect(provider)

        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state)
    }

    @Test
    fun providerFailsWhenNoCollectorCanRun() = runTest {
        stkStream.probeCall = { mapOf(stk to needsLsposed()) }
        val provider = provider(streams = listOf(stkStream))
        collect(provider)

        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state)
    }

    @Test
    fun restartContinuesFromTheLastEventTimeOfTheCollector() = runTest {
        var attempt = 0
        telephony.eventsCall = {
            attempt += 1
            flow {
                if (attempt <= 2) emit(event(attempt.toLong(), wallMs = 60_000L + attempt))
                throw IllegalStateException("broken")
            }
        }
        val signal = MutableSharedFlow<Unit>()
        val provider = provider(restartSignal = signal)
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()
        signal.emit(Unit)
        testScheduler.runCurrent()
        signal.emit(Unit)
        testScheduler.runCurrent()

        assertEquals(listOf(50_000L, 60_001L, 60_002L), telephony.sinceValues)
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
    }

    @Test
    fun collectorConditionSetsTheHealth() = runTest {
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.RUNNING, provider.health.value.state)

        telephony.conditionFlow.value = StreamCondition.DEGRADED
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)

        telephony.conditionFlow.value = StreamCondition.UNAVAILABLE
        simStream.conditionFlow.value = StreamCondition.UNAVAILABLE
        stkStream.conditionFlow.value = StreamCondition.UNAVAILABLE
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state)
    }

    @Test
    fun healthIsStartingUntilTheEventsAreCollected() = runTest {
        val provider = provider()
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)

        provider.start(baseline)

        assertEquals(ProviderHealth.State.STARTING, provider.health.value.state)
        collect(provider)
        assertEquals(ProviderHealth.State.RUNNING, provider.health.value.state)
    }

    @Test
    fun healthCountsDeliveredAndDroppedEventsSinceTheStart() = runTest {
        telephony.droppedCount = 5
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        telephony.droppedCount = 7
        telephony.send(event(1, wallMs = 70_000L))
        telephony.send(event(2, wallMs = 71_000L))
        testScheduler.runCurrent()

        val health = provider.health.value
        assertEquals(2, health.eventsDelivered)
        assertEquals(2, health.eventsDropped)
        assertEquals(71_000L, health.lastEventWallMs)
    }

    @Test
    fun stopClosesEveryCollectorAndTheNextStartContinuesTheFlow() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        provider.stop()
        testScheduler.runCurrent()

        assertEquals(listOf(0, 0, 0), listOf(telephony.open, simStream.open, stkStream.open))
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)

        provider.start(baseline)
        testScheduler.runCurrent()
        telephony.send(event(9))
        testScheduler.runCurrent()
        assertEquals(listOf(9L), got.map { it.seq })
    }

    @Test
    fun startTwiceWithTheSameConfigKeepsTheCollectors() = runTest {
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(listOf(50_000L), telephony.sinceValues)
    }

    @Test
    fun startWithAnotherConfigRestartsTheCollectors() = runTest {
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        provider.start(baseline.copy(streams = setOf(cell)))
        testScheduler.runCurrent()

        assertEquals(2, telephony.sinceValues.size)
        assertEquals(1, telephony.open)
        assertEquals(0, simStream.open)
    }

    @Test
    fun startWithASequenceNumberMovesTheCounters() = runTest {
        val sequences = SourceSequences(setOf(Source.SOURCE_FW))
        val provider = provider(sequences = sequences)

        provider.start(baseline.copy(fromSeq = 500L))

        assertEquals(500L, sequences.next(Source.SOURCE_FW))
    }

    @Test
    fun secondConcurrentCollectionFails() = runTest {
        val provider = provider()
        collect(provider)

        assertFailsWith<IllegalStateException> { provider.events().collect { } }
    }

    @Test
    fun metaListsEveryCapabilityAndTheBackendIsAosp() {
        val provider = provider()

        assertEquals(setOf(cell, sim, stk), provider.meta.provides)
        assertEquals(emptySet(), provider.meta.requires)
        assertEquals("aosp", provider.backendId)
    }

    @Test
    fun streamsMayNotShareACapabilityOrAName() {
        assertFailsWith<IllegalArgumentException> {
            provider(streams = listOf(FakeStream("a", setOf(cell)), FakeStream("b", setOf(cell))))
        }
        assertFailsWith<IllegalArgumentException> {
            provider(streams = listOf(FakeStream("a", setOf(cell)), FakeStream("a", setOf(sim))))
        }
    }
}
