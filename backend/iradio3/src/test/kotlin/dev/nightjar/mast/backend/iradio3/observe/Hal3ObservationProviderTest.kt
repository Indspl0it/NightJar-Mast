package dev.nightjar.mast.backend.iradio3.observe

import app.cash.turbine.test
import dev.nightjar.mast.backend.iradio3.probe.ApiResult
import dev.nightjar.mast.backend.iradio3.probe.Hal3Api
import dev.nightjar.mast.backend.iradio3.probe.Hal3Capabilities
import dev.nightjar.mast.backend.iradio3.probe.Hal3ProbeReport
import dev.nightjar.mast.backend.iradio3.probe.Hal3ProbeTest
import dev.nightjar.mast.backend.iradio3.probe.REASON_FEATURE_OFF_BY_PHONE_MAKER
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class Hal3ObservationProviderTest {

    private class FakeSource(var route: Boolean? = true) : Hal3EventSource {
        val channel = Channel<Hal3Report>(Channel.UNLIMITED)
        var reportsCall: () -> Flow<Hal3Report> = { channel.receiveAsFlow() }
        var collections = 0
        var open = 0

        override suspend fun canDeliver(): Boolean? = route

        override fun reports(): Flow<Hal3Report> {
            collections += 1
            return reportsCall().onStart { open += 1 }.onCompletion { open -= 1 }
        }
    }

    private val source = FakeSource()
    private val baseline = ObservationConfig(maskSet = MaskSet.BASELINE)
    private val slots = mapOf(11 to 0, 12 to 1)

    private fun provider(
        report: suspend () -> Hal3ProbeReport = { Hal3ProbeTest.reportWith() },
        restartSignal: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow(),
    ) = Hal3ObservationProvider(report, source, { slots[it] }, restartSignal)

    private fun ctx(timeout: Duration = 5.seconds) =
        ProbeContext(installLevel = InstallLevel.L1, sims = listOf(SimSlot(0)), profile = null, timeout = timeout)

    private fun referenceDeviceReport() = Hal3ProbeTest.reportWith(
        Hal3Api.IDENTIFIER_DISCLOSURE_GET to ApiResult.Throws("UnsupportedOperationException"),
        Hal3Api.IDENTIFIER_DISCLOSURE_SET to ApiResult.Throws("UnsupportedOperationException"),
        Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET to ApiResult.Throws("UnsupportedOperationException"),
        Hal3Api.NULL_CIPHER_NOTIFICATIONS_SET to ApiResult.Throws("UnsupportedOperationException"),
    )

    private fun update(subscriptionId: Int?, event: Int = 4, wallMs: Long = 2_000L) = SecurityAlgorithmReport(
        subscriptionId = subscriptionId,
        elapsedNanos = 1_000L,
        wallMs = wallMs,
        connectionEvent = event,
        encryption = 43,
        integrity = 43,
        unprotectedEmergency = false,
    )

    private fun TestScope.collect(provider: Hal3ObservationProvider): MutableList<NormalizedEvent> {
        val got = mutableListOf<NormalizedEvent>()
        backgroundScope.launch { provider.events().collect { got += it } }
        testScheduler.runCurrent()
        return got
    }

    @Test
    fun referenceDeviceReportsThePhoneMakerReasonAndEmitsNoEvents() = runTest {
        val provider = provider(report = { referenceDeviceReport() })
        val got = collect(provider)

        val result = provider.probe(ctx())
        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(AvailabilityStatus.UNAVAILABLE, result.getValue(Hal3Capabilities.SECURITY_ALGORITHMS).status)
        assertEquals(REASON_FEATURE_OFF_BY_PHONE_MAKER, result.getValue(Hal3Capabilities.IDENTIFIER_DISCLOSURE).reasonKey)
        assertEquals(0, source.collections, "The event source never runs")
        assertEquals(emptyList(), got)
        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state)
        assertEquals(REASON_FEATURE_OFF_BY_PHONE_MAKER, provider.health.value.reasonKey)
        assertEquals(emptySet(), provider.provides())
    }

    @Test
    fun workingApisWithARouteAreProvided() = runTest {
        val provider = provider()

        provider.probe(ctx())

        assertEquals(Hal3Capabilities.OBSERVATION.keys, provider.provides())
        assertNotNull(provider.report.value)
    }

    @Test
    fun workingApisWithoutARouteNeedTheHook() = runTest {
        source.route = false
        val provider = provider()

        val result = provider.probe(ctx())

        assertEquals(CapabilityReasons.NEEDS_LSPOSED, result.getValue(Hal3Capabilities.SECURITY_ALGORITHMS).reasonKey)
        assertEquals(emptySet(), provider.provides())
    }

    @Test
    fun probeThatNeverAnswersIsNotProbed() = runTest {
        val provider = provider(report = { awaitCancellation() })

        val result = provider.probe(ctx(timeout = 2.seconds))

        assertEquals(setOf(CapabilityReasons.NOT_PROBED), result.values.map { it.reasonKey }.toSet())
        assertNull(provider.report.value)
    }

    @Test
    fun probeThatThrowsIsNotProbed() = runTest {
        val provider = provider(report = { throw IllegalStateException("binder") })

        val result = provider.probe(ctx())

        assertEquals(setOf(AvailabilityStatus.UNVERIFIED), result.values.map { it.status }.toSet())
    }

    @Test
    fun reportsBecomeHal3EventsWithTheirSimInOrder() = runTest {
        val provider = provider()
        provider.events().test {
            provider.start(baseline)
            source.channel.trySend(update(subscriptionId = 12))
            source.channel.trySend(
                IdentifierDisclosureReport(subscriptionId = 11, elapsedNanos = 5L, wallMs = 6L, identifier = 1, protocolMessage = 1, emergency = false),
            )
            source.channel.trySend(update(subscriptionId = null))

            val first = awaitItem()
            assertEquals(Source.SOURCE_HAL3, first.source)
            assertEquals(Confidence.CONFIDENCE_MEDIUM, first.confidence)
            assertEquals("iradio3", first.backend)
            assertEquals(1, first.sim)
            assertNotNull(first.security_mode_observed)
            val second = awaitItem()
            assertEquals(0, second.sim)
            assertNotNull(second.identity_requested)
            val third = awaitItem()
            assertEquals(-1, third.sim)
            assertEquals(listOf(1L, 2L, 3L), listOf(first.seq, second.seq, third.seq))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun reportsTheContractCannotExpressAreCounted() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        source.channel.trySend(update(subscriptionId = 11, event = 6))
        testScheduler.runCurrent()

        assertEquals(emptyList(), got)
        assertEquals(1L, provider.unmappedReports)
    }

    @Test
    fun simFilterKeepsChosenSimsAndDeviceEvents() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline.copy(sims = setOf(SimSlot(0))))
        testScheduler.runCurrent()

        source.channel.trySend(update(subscriptionId = 11))
        source.channel.trySend(update(subscriptionId = 12))
        source.channel.trySend(update(subscriptionId = 99))
        testScheduler.runCurrent()

        assertEquals(listOf(0, -1), got.map { it.sim })
    }

    @Test
    fun failingSourceWaitsForARestartSignalAndNeverRestartsByTime() = runTest {
        source.reportsCall = { flow { throw IllegalStateException("broken") } }
        val signal = kotlinx.coroutines.flow.MutableSharedFlow<Unit>()
        val provider = provider(restartSignal = signal)
        collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
        testScheduler.advanceTimeBy(3_600_000)
        testScheduler.runCurrent()
        assertEquals(1, source.collections, "No timer restarts the source")

        signal.emit(Unit)
        testScheduler.runCurrent()

        assertEquals(2, source.collections)
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)
    }

    @Test
    fun healthIsStartingUntilCollectedThenRunningAndCountsEvents() = runTest {
        val provider = provider()
        provider.start(baseline)
        assertEquals(ProviderHealth.State.STARTING, provider.health.value.state)

        collect(provider)
        assertEquals(ProviderHealth.State.RUNNING, provider.health.value.state)
        source.channel.trySend(update(subscriptionId = 11, wallMs = 9_000L))
        testScheduler.runCurrent()

        assertEquals(1, provider.health.value.eventsDelivered)
        assertEquals(9_000L, provider.health.value.lastEventWallMs)
    }

    @Test
    fun stopClosesTheSourceAndTheNextStartContinues() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline)
        testScheduler.runCurrent()

        provider.stop()
        testScheduler.runCurrent()
        assertEquals(0, source.open)
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)

        provider.start(baseline)
        testScheduler.runCurrent()
        source.channel.trySend(update(subscriptionId = 11))
        testScheduler.runCurrent()
        assertEquals(1, got.size)
    }

    @Test
    fun startWithASequenceNumberContinuesFromIt() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline.copy(fromSeq = 40L))
        testScheduler.runCurrent()

        source.channel.trySend(update(subscriptionId = 11))
        testScheduler.runCurrent()

        assertEquals(listOf(40L), got.map { it.seq })
    }

    @Test
    fun startWithOtherBackendsStreamsDoesNothing() = runTest {
        val provider = provider()
        collect(provider)

        provider.start(baseline.copy(streams = setOf(CapabilityId("obs.cell.serving"))))
        testScheduler.runCurrent()

        assertEquals(0, source.collections)
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)
    }

    @Test
    fun secondConcurrentCollectionFails() = runTest {
        val provider = provider()
        collect(provider)

        assertFailsWith<IllegalStateException> { provider.events().collect { } }
    }

    @Test
    fun controlsComeFromTheLastReport() = runTest {
        val provider = provider()
        assertEquals(
            setOf(CapabilityReasons.NOT_PROBED),
            provider.controlAvailability().values.map { it.reasonKey }.toSet(),
        )

        provider.probe(ctx())

        assertEquals(
            setOf(AvailabilityStatus.UNVERIFIED),
            provider.controlAvailability().values.map { it.status }.toSet(),
        )
    }

    @Test
    fun metaListsTheObservationCapabilities() = runTest {
        val provider = provider()

        assertEquals(Hal3Capabilities.OBSERVATION.keys, provider.meta.provides)
        assertEquals("iradio3", provider.backendId)
    }
}
