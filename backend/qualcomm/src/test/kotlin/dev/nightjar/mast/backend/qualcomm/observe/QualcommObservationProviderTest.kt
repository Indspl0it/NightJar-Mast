package dev.nightjar.mast.backend.qualcomm.observe

import app.cash.turbine.test
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClientStats
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.Health
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import nightjar.contract.v1.SuciProvisioning
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class QualcommObservationProviderTest {

    private class FakeLink : BridgeLink {
        override val health = MutableStateFlow(BridgeHealth.INITIAL)
        override val stats = MutableStateFlow(BridgeClientStats())
        val channel = Channel<NormalizedEvent>(Channel.UNLIMITED)
        override val events: Flow<NormalizedEvent> = channel.receiveAsFlow()
        var starts = 0
        var stops = 0

        override fun start() {
            starts += 1
        }

        override suspend fun stop() {
            stops += 1
            health.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
        }
    }

    private val decoded = QualcommCapabilities.DECODED_LOG
    private val meta = QualcommCapabilities.LOG_METADATA
    private val ota = QualcommCapabilities.PLAINTEXT_OTA
    private val pipeline = QualcommEvidence.PIPELINE_HEALTH
    private val ring = QualcommEvidence.RING_BUFFER
    private val remoteproc = QualcommEvidence.MODEM_REMOTEPROC
    private val link = FakeLink()
    private val baseline = ObservationConfig(maskSet = MaskSet.BASELINE)

    private fun TestScope.provider() = QualcommObservationProvider(link, backgroundScope)

    private fun ctx(timeout: Duration = 5.seconds) =
        ProbeContext(installLevel = InstallLevel.L1, sims = listOf(SimSlot(0)), profile = null, timeout = timeout)

    private fun up(status: Health? = Health(transports = listOf("diag"), remoteproc_state = "running")) =
        BridgeHealth(BridgeState.UP, sessionId = 1L, status = status)

    private fun event(seq: Long, sim: Int = 0, source: Source = Source.SOURCE_F3, wallMs: Long = 1_000L) =
        NormalizedEvent(seq = seq, sim = sim, source = source, backend = "qualcomm", ts_wall_ms = wallMs)

    private fun TestScope.collect(provider: QualcommObservationProvider): MutableList<NormalizedEvent> {
        val got = mutableListOf<NormalizedEvent>()
        backgroundScope.launch { provider.events().collect { got += it } }
        testScheduler.runCurrent()
        return got
    }

    private fun suciEvent(seq: Long) = event(seq).copy(
        suci_provisioning = SuciProvisioning(scheme_id = 1, hn_key_present = true, hn_key_id = 1),
    )

    @Test
    fun theFirstSimSettingsReadIsSentAgainOnceAfterAProbeReportsItsCapability() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline)
        link.health.value = up()
        val first = suciEvent(1)
        link.channel.trySend(first)
        testScheduler.runCurrent()
        // The next event, before a probe reported the capability, brings no replay.
        link.channel.trySend(event(2))
        testScheduler.runCurrent()
        assertEquals(listOf(1L, 2L), got.map { it.seq })

        val result = provider.probe(ctx())
        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.SIM_SUCI_PROFILE).status)
        link.channel.trySend(event(3))
        testScheduler.runCurrent()
        // The kept read comes again, unchanged, before the event that follows the probe.
        assertEquals(listOf(1L, 2L, 1L, 3L), got.map { it.seq })
        assertEquals(first, got[2])

        // Once only: a later probe and a later event bring no second replay.
        provider.probe(ctx())
        link.channel.trySend(event(4))
        testScheduler.runCurrent()
        assertEquals(listOf(1L, 2L, 1L, 3L, 4L), got.map { it.seq })
    }

    @Test
    fun aSimSettingsReadWithStoredEvidenceIsNotSentAgain() = runTest {
        val stored = EvidenceRecord("build-1", setOf(QualcommEvidence.SIM_SUCI_PROFILE))
        val store = object : QualcommEvidenceStore {
            override fun load(): EvidenceRecord = stored

            override fun save(record: EvidenceRecord) = Unit
        }
        val provider = QualcommObservationProvider(link, backgroundScope, store)
        val got = collect(provider)
        provider.start(baseline)
        link.health.value = up()
        link.channel.trySend(suciEvent(1))
        testScheduler.runCurrent()
        provider.probe(ctx())
        link.channel.trySend(event(2))
        testScheduler.runCurrent()
        assertEquals(listOf(1L, 2L), got.map { it.seq })
    }

    @Test
    fun storedEvidenceWithoutAModemBuildProvesNothingAfterARestart() = runTest {
        val stored = EvidenceRecord("", setOf(QualcommEvidence.NAS_IDENTITY_REQUEST, QualcommEvidence.SIM_SUCI_PROFILE))
        val store = object : QualcommEvidenceStore {
            override fun load(): EvidenceRecord = stored

            override fun save(record: EvidenceRecord) = Unit
        }
        val provider = QualcommObservationProvider(link, backgroundScope, store)

        assertEquals(emptySet<CapabilityId>(), provider.provenCapabilities())
    }

    @Test
    fun storedEvidenceWithAModemBuildStillProvesItsCapabilities() = runTest {
        val stored = EvidenceRecord("build-1", setOf(QualcommEvidence.NAS_IDENTITY_REQUEST))
        val store = object : QualcommEvidenceStore {
            override fun load(): EvidenceRecord = stored

            override fun save(record: EvidenceRecord) = Unit
        }
        val provider = QualcommObservationProvider(link, backgroundScope, store)

        assertEquals(setOf(QualcommEvidence.NAS_IDENTITY_REQUEST), provider.provenCapabilities())
    }

    @Test
    fun decoderCountersProveTheDecodedLogAndProvidesListsOnlyIt() = runTest {
        link.health.value = up(Health(transports = listOf("diag"), decoder = DecoderStats(f3_total = 40, meta_total = 0)))
        val provider = provider()

        val result = provider.probe(ctx())

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(decoded).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(meta).status)
        assertEquals(CapabilityReasons.T2_ONLY, result.getValue(ota).reasonKey)
        // The status frame also proves the health report and the ring buffer.
        assertEquals(setOf(decoded, pipeline, ring), provider.provides())
    }

    @Test
    fun counterAboveTheSignedRangeStillProves() = runTest {
        link.health.value = up(Health(transports = listOf("diag"), decoder = DecoderStats(meta_total = -5)))

        val result = provider().probe(ctx())

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(meta).status)
    }

    @Test
    fun noOpenLogTransportAndNoEventsIsUnavailable() = runTest {
        link.health.value = up(Health(transports = emptyList()))

        val result = provider().probe(ctx())

        val logSources = QualcommCapabilities.ALL + QualcommEvidence.EVENT_PROVEN -
            setOf(QualcommEvidence.AUDIT_MODEM_CLIENTS)
        assertEquals(setOf(AvailabilityStatus.UNAVAILABLE), logSources.map { result.getValue(it).status }.toSet())
    }

    @Test
    fun seenEventSourcesProveTheirCapabilities() = runTest {
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        link.health.value = up()
        link.channel.trySend(event(1, source = Source.SOURCE_OTA))
        link.channel.trySend(event(2, source = Source.SOURCE_META))
        testScheduler.runCurrent()

        val result = provider.probe(ctx())

        assertEquals(setOf(meta, ota, pipeline, ring, remoteproc), provider.provides())
        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(decoded).status)
    }

    @Test
    fun provenCapabilityIsDegradedWhileTheModemDoesNotWork() = runTest {
        link.health.value = up(Health(transports = listOf("diag"), decoder = DecoderStats(f3_total = 1), remoteproc_state = "crashed"))

        val result = provider().probe(ctx())

        assertEquals(AvailabilityStatus.DEGRADED, result.getValue(decoded).status)
    }

    @Test
    fun unknownModemStateProvesNoFault() {
        assertEquals(false, modemNotWorking(Health(remoteproc_state = "unknown")))
        assertEquals(false, modemNotWorking(Health(remoteproc_state = "")))
        assertEquals(false, modemNotWorking(null))
        assertEquals(true, modemNotWorking(Health(remoteproc_state = "restarting")))
    }

    @Test
    fun apiMismatchIsUnavailableWithItsReason() = runTest {
        link.health.value = BridgeHealth(BridgeState.REFUSED, BridgeReasons.API_MISMATCH)

        val result = provider().probe(ctx())

        assertEquals(AvailabilityStatus.UNAVAILABLE, result.getValue(decoded).status)
        assertEquals(CapabilityReasons.BRIDGE_API_MISMATCH, result.getValue(decoded).reasonKey)
    }

    @Test
    fun bridgeThatDoesNotRunIsUnverifiedAndNeedsRoot() = runTest {
        link.health.value = BridgeHealth(BridgeState.DOWN, BridgeReasons.CONNECT_FAILED)

        val result = provider().probe(ctx())

        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(decoded).status)
        assertEquals(CapabilityReasons.NEEDS_ROOT, result.getValue(decoded).reasonKey)
        assertEquals(emptySet(), provider().provides())
    }

    @Test
    fun clientThatWasNotStartedGivesNotProbedAtOnce() = runTest {
        val result = provider().probe(ctx())

        assertEquals(CapabilityReasons.NOT_PROBED, result.getValue(decoded).reasonKey)
        assertEquals(0L, testScheduler.currentTime, "The probe does not wait for a client that is not started")
    }

    @Test
    fun probeWaitsForTheFirstHealthFrameWithinTheTimeout() = runTest {
        link.health.value = BridgeHealth(BridgeState.CONNECTING)
        val provider = provider()
        backgroundScope.launch {
            kotlinx.coroutines.delay(1_000)
            link.health.value = up(Health(transports = listOf("diag"), decoder = DecoderStats(f3_total = 3)))
        }

        val result = provider.probe(ctx())

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(decoded).status)
    }

    @Test
    fun probeThatTimesOutIsNotVerified() = runTest {
        link.health.value = up(status = null)

        val result = provider().probe(ctx(timeout = 2.seconds))

        assertEquals(setOf(AvailabilityStatus.UNVERIFIED), result.values.map { it.status }.toSet())
    }

    @Test
    fun eventsWaitForStartThenEachBridgeEventGivesExactlyOneEventInOrder() = runTest {
        val provider = provider()
        provider.events().test {
            link.channel.trySend(event(1))
            expectNoEvents()

            provider.start(baseline)
            link.channel.trySend(event(2, sim = 1))
            link.channel.trySend(event(3, sim = -1, source = Source.SOURCE_META))

            assertEquals(1L, awaitItem().seq)
            assertEquals(2L, awaitItem().seq)
            assertEquals(3L, awaitItem().seq)
            expectNoEvents()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun simFilterKeepsTheChosenSimsAndDeviceEvents() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline.copy(sims = setOf(SimSlot(0))))

        link.channel.trySend(event(1, sim = 0))
        link.channel.trySend(event(2, sim = 1))
        link.channel.trySend(event(3, sim = -1))
        testScheduler.runCurrent()

        assertEquals(listOf(1L, 3L), got.map { it.seq })
    }

    @Test
    fun anEventOfAnIndexThatIsNoSimSlotGoesOnAsDeviceWide() = runTest {
        val provider = QualcommObservationProvider(link, backgroundScope, activeSlots = { setOf(0, 1) })
        val got = collect(provider)
        provider.start(baseline)

        link.channel.trySend(event(1, sim = 0, source = Source.SOURCE_META))
        link.channel.trySend(event(2, sim = 1, source = Source.SOURCE_META))
        // The modem log sub ID 2 on a phone with two SIM slots stands for no SIM, not for a third SIM.
        link.channel.trySend(event(3, sim = 2, source = Source.SOURCE_META))
        link.channel.trySend(event(4, sim = -1, source = Source.SOURCE_META))
        testScheduler.runCurrent()

        assertEquals(listOf(0, 1, -1, -1), got.map { it.sim })
        assertEquals(listOf(1L, 2L, 3L, 4L), got.map { it.seq })
    }

    @Test
    fun withoutKnownSlotsNoEventMoves() = runTest {
        val provider = QualcommObservationProvider(link, backgroundScope, activeSlots = { emptySet() })
        val got = collect(provider)
        provider.start(baseline)

        link.channel.trySend(event(1, sim = 5))
        testScheduler.runCurrent()

        assertEquals(listOf(5), got.map { it.sim })
    }

    @Test
    fun eventsThatTheClientHeldAtTheStopAreStillDelivered() = runTest {
        val provider = provider()
        val got = collect(provider)
        provider.start(baseline.copy(sims = setOf(SimSlot(0))))
        // The collector reads the client once the run started; only then can the client hold events.
        testScheduler.runCurrent()
        provider.stop()

        // The client received these before its loop stopped. They are not acknowledged and lost.
        link.channel.trySend(event(1, sim = 0))
        link.channel.trySend(event(2, sim = 1))
        testScheduler.runCurrent()

        assertEquals(listOf(1L, 2L), got.map { it.seq })
        assertEquals(1, link.stops)
    }

    @Test
    fun startAndStopDriveTheClientOnce() = runTest {
        val provider = provider()

        provider.start(baseline)
        provider.start(baseline.copy(sims = setOf(SimSlot(1))))
        assertEquals(1, link.starts)

        provider.stop()
        provider.stop()
        assertEquals(1, link.stops)
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)
    }

    @Test
    fun startWithOnlyOtherBackendsStreamsDoesNotStartTheClient() = runTest {
        val provider = provider()

        provider.start(baseline.copy(streams = setOf(CapabilityId("obs.cell.serving"))))

        assertEquals(0, link.starts)
        assertEquals(ProviderHealth.State.STOPPED, provider.health.value.state)
    }

    @Test
    fun healthFollowsTheBridgeState() = runTest {
        link.health.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
        val provider = provider()
        provider.start(baseline)
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.STARTING, provider.health.value.state, "An old stop is not a failure")

        link.health.value = BridgeHealth(BridgeState.CONNECTING)
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.STARTING, provider.health.value.state)

        link.health.value = up()
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.RUNNING, provider.health.value.state)

        link.health.value = up(Health(transports = listOf("diag"), remoteproc_state = "offline"))
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.DEGRADED, provider.health.value.state)

        link.health.value = BridgeHealth(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED)
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state)
        assertNull(provider.health.value.reasonKey)

        link.health.value = BridgeHealth(BridgeState.REFUSED, BridgeReasons.API_MISMATCH)
        testScheduler.runCurrent()
        assertEquals(CapabilityReasons.BRIDGE_API_MISMATCH, provider.health.value.reasonKey)

        link.health.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
        testScheduler.runCurrent()
        assertEquals(ProviderHealth.State.FAILED, provider.health.value.state, "A stop by another user of the client is a failure")
    }

    @Test
    fun healthCountsDeliveredAndBridgeDroppedEventsSinceTheStart() = runTest {
        link.stats.value = BridgeClientStats(droppedByBridge = 10)
        val provider = provider()
        collect(provider)
        provider.start(baseline)
        link.health.value = up()

        link.stats.value = BridgeClientStats(droppedByBridge = 13)
        link.channel.trySend(event(1, wallMs = 5_000L))
        link.channel.trySend(event(2, wallMs = 6_000L))
        testScheduler.runCurrent()

        val health = provider.health.value
        assertEquals(2, health.eventsDelivered)
        assertEquals(3, health.eventsDropped)
        assertEquals(6_000L, health.lastEventWallMs)
    }

    @Test
    fun maskSetAndDecoderCountersAreExposed() = runTest {
        val provider = provider()
        assertNull(provider.requestedMaskSet.value)
        assertNull(provider.decoderStats())

        provider.start(baseline)
        link.health.value = up(Health(transports = listOf("diag"), decoder = DecoderStats(f3_unmatched = 7)))

        assertEquals(MaskSet.BASELINE, provider.requestedMaskSet.value)
        assertEquals(7, provider.decoderStats()?.f3_unmatched)
        provider.stop()
        assertNull(provider.requestedMaskSet.value)
    }

    @Test
    fun secondConcurrentCollectionFails() = runTest {
        val provider = provider()
        collect(provider)

        assertFailsWith<IllegalStateException> { provider.events().collect { } }
    }

    @Test
    fun metaNamesTheCapabilitiesAndRoot() = runTest {
        val provider = provider()

        assertEquals(QualcommCapabilities.ALL + QualcommEvidence.ALL, provider.meta.provides)
        assertEquals(setOf(CapabilityId("sys.root")), provider.meta.requires)
        assertEquals("qualcomm", provider.backendId)
    }
}
