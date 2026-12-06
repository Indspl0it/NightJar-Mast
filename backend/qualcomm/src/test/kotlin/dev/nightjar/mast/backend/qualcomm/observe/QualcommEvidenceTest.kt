package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClientStats
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import dev.nightjar.mast.dal.api.model.ProbeContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Health
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.Layer
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.Source
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class QualcommEvidenceTest {

    private class FakeLink : BridgeLink {
        override val health = MutableStateFlow(BridgeHealth.INITIAL)
        override val stats = MutableStateFlow(BridgeClientStats())
        val channel = Channel<NormalizedEvent>(Channel.UNLIMITED)
        override val events: Flow<NormalizedEvent> = channel.receiveAsFlow()

        override fun start() = Unit

        override suspend fun stop() {
            health.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
        }
    }

    private class MemoryStore(var record: EvidenceRecord? = null) : QualcommEvidenceStore {
        var saves = 0

        override fun load(): EvidenceRecord? = record

        override fun save(record: EvidenceRecord) {
            saves += 1
            this.record = record
        }
    }

    private val link = FakeLink()
    private val ctx = ProbeContext(installLevel = InstallLevel.L1, sims = listOf(SimSlot(0)), profile = null, timeout = 5.seconds)

    private fun up(transports: List<String> = listOf("diag"), remoteproc: String = "running") =
        BridgeHealth(BridgeState.UP, sessionId = 1L, status = Health(transports = transports, remoteproc_state = remoteproc))

    private fun f3(seq: Long) = NormalizedEvent(seq = seq, sim = 0, source = Source.SOURCE_F3, backend = "qualcomm")

    private fun TestScope.provider(store: QualcommEvidenceStore): QualcommObservationProvider {
        val io = StandardTestDispatcher(testScheduler)
        return QualcommObservationProvider(link, backgroundScope, store, io)
    }

    @Test
    fun everyDetailedCapabilityIsInTheCatalog() {
        QualcommEvidence.ALL.forEach { assertTrue(it in CapabilityCatalog, "Not in the catalog: $it") }
    }

    @Test
    fun securityModeLayersProveTheirOwnCapabilities() {
        val nas = f3(1).copy(security_mode_observed = SecurityModeObserved(layer = Layer.LAYER_NAS))
        val rrc = f3(2).copy(security_mode_observed = SecurityModeObserved(layer = Layer.LAYER_AS))
        val gsm = f3(3).copy(security_mode_observed = SecurityModeObserved(net_type = NetType.NET_TYPE_GSM, ciphering_on = true))

        assertEquals(setOf(QualcommEvidence.NAS_SECURITY_MODE), QualcommEvidence.capabilitiesOf(nas))
        assertEquals(setOf(QualcommEvidence.RRC_SECURITY_MODE), QualcommEvidence.capabilitiesOf(rrc))
        assertEquals(setOf(QualcommEvidence.GSM_CIPHER_STATE), QualcommEvidence.capabilitiesOf(gsm))
    }

    @Test
    fun nasAndRrcEventsProveTheirProcedureOnly() {
        val auth = f3(1).copy(
            nas_procedure_observed = NasProcedureObserved(procedure = NasProcedureObserved.Procedure.PROCEDURE_AUTH_REQUEST),
        )
        val enquiry = f3(2).copy(rrc_event_observed = RrcEventObserved(kind = RrcEventObserved.Kind.KIND_UE_CAPABILITY_ENQUIRY))
        val setup = f3(3).copy(rrc_event_observed = RrcEventObserved(kind = RrcEventObserved.Kind.KIND_CONNECTION_SETUP))

        assertEquals(setOf(QualcommEvidence.NAS_AUTH), QualcommEvidence.capabilitiesOf(auth))
        assertEquals(setOf(QualcommEvidence.RRC_UE_CAPABILITY_ENQUIRY), QualcommEvidence.capabilitiesOf(enquiry))
        assertEquals(emptySet(), QualcommEvidence.capabilitiesOf(setup))
    }

    @Test
    fun pagingWithAnIdentityProvesThePagingIdentityCapability() {
        val known = f3(1).copy(paging_observed = PagingObserved(id_type = IdentityType.IDENTITY_TYPE_S_TMSI, matched_self = true))
        val counter = f3(2).copy(paging_observed = PagingObserved(aggregate_count = 4))

        assertEquals(setOf(QualcommEvidence.PAGING_IDENTITY), QualcommEvidence.capabilitiesOf(known))
        assertEquals(emptySet<CapabilityId>(), QualcommEvidence.capabilitiesOf(counter))
    }

    @Test
    fun aGapMarkerProvesNothing() {
        val gap = f3(1).copy(source = Source.SOURCE_BRIDGE, monitoring_gap = MonitoringGap(reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN))

        assertEquals(emptySet(), QualcommEvidence.capabilitiesOf(gap))
    }

    @Test
    fun statusFrameProvesHealthRingAndModemStateOnlyWhenReported() {
        assertEquals(
            setOf(QualcommEvidence.PIPELINE_HEALTH, QualcommEvidence.RING_BUFFER, QualcommEvidence.MODEM_REMOTEPROC),
            QualcommEvidence.statusEvidence(Health(remoteproc_state = "running")),
        )
        assertEquals(
            setOf(QualcommEvidence.PIPELINE_HEALTH, QualcommEvidence.RING_BUFFER),
            QualcommEvidence.statusEvidence(Health(remoteproc_state = " ")),
        )
    }

    @Test
    fun detailedClaimsFollowProofAndTheLogTransport() {
        val proven = setOf(QualcommEvidence.NAS_REJECT)
        val open = detailedAvailability(up(), proven, emptyMap())
        val closed = detailedAvailability(up(transports = emptyList()), proven, emptyMap())

        assertEquals(AvailabilityStatus.AVAILABLE, open.getValue(QualcommEvidence.NAS_REJECT).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, open.getValue(QualcommEvidence.NAS_AUTH).status)
        assertEquals(AvailabilityStatus.AVAILABLE, open.getValue(QualcommEvidence.MODEM_REMOTEPROC).status)
        assertEquals(AvailabilityStatus.UNAVAILABLE, closed.getValue(QualcommEvidence.NAS_AUTH).status)
        assertEquals(AvailabilityStatus.UNVERIFIED, closed.getValue(QualcommEvidence.AUDIT_MODEM_CLIENTS).status)
    }

    @Test
    fun aModemThatDoesNotWorkDegradesEventProofsButNotTheModemState() {
        val result = detailedAvailability(up(remoteproc = "crashed"), setOf(QualcommEvidence.NAS_REJECT), emptyMap())

        assertEquals(AvailabilityStatus.DEGRADED, result.getValue(QualcommEvidence.NAS_REJECT).status)
        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.MODEM_REMOTEPROC).status)
    }

    @Test
    fun aBridgeThatIsNotUpCopiesTheDecodedLogState() {
        val down = BridgeHealth(BridgeState.DOWN, BridgeReasons.CONNECT_FAILED)
        val base = qualcommAvailability(down, emptySet())

        val result = detailedAvailability(down, setOf(QualcommEvidence.NAS_REJECT), base)

        val expected = base.getValue(QualcommCapabilities.DECODED_LOG)
        QualcommEvidence.ALL.forEach { assertEquals(expected, result.getValue(it), "$it") }
    }

    @Test
    fun aDeliveredEventMakesItsCapabilityAvailableAndIsStored() = runTest {
        val store = MemoryStore()
        val provider = provider(store)
        backgroundScope.launch { provider.events().collect { } }
        provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
        link.health.value = up()
        link.channel.trySend(f3(1).copy(reject_received = RejectReceived(cause = 3)))
        testScheduler.advanceUntilIdle()

        val result = provider.probe(ctx)

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.NAS_REJECT).status)
        assertEquals(setOf(QualcommEvidence.NAS_REJECT), store.record?.capabilities)
    }

    @Test
    fun storedEvidenceCountsAfterAnAppStart() = runTest {
        val store = MemoryStore(EvidenceRecord("MPSS.TEST.1", setOf(QualcommEvidence.NAS_IDENTITY_REQUEST)))
        link.health.value = up()

        val result = provider(store).probe(ctx)

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.NAS_IDENTITY_REQUEST).status)
    }

    @Test
    fun anotherModemBuildDropsTheStoredEvidence() = runTest {
        val store = MemoryStore(EvidenceRecord("MPSS.TEST.1", setOf(QualcommEvidence.NAS_IDENTITY_REQUEST)))
        val provider = provider(store)
        backgroundScope.launch { provider.events().collect { } }
        provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
        link.health.value = up()
        link.channel.trySend(f3(1).copy(modem_build_info = ModemBuildInfo(ext_build_id = "MPSS.TEST.2")))
        testScheduler.advanceUntilIdle()

        val result = provider.probe(ctx)

        assertEquals(AvailabilityStatus.UNVERIFIED, result.getValue(QualcommEvidence.NAS_IDENTITY_REQUEST).status)
        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.MODEM_BUILD).status)
        assertEquals("MPSS.TEST.2", store.record?.modemBuild)
    }

    @Test
    fun aStoreThatFailsLeavesTheSessionProofs() = runTest {
        val failing = object : QualcommEvidenceStore {
            override fun load(): EvidenceRecord? = throw IllegalStateException("broken")

            override fun save(record: EvidenceRecord) = throw IllegalStateException("broken")
        }
        val provider = provider(failing)
        backgroundScope.launch { provider.events().collect { } }
        provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
        link.health.value = up()
        link.channel.trySend(f3(1).copy(identity_requested = IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI)))
        testScheduler.advanceUntilIdle()

        val result = provider.probe(ctx)

        assertEquals(AvailabilityStatus.AVAILABLE, result.getValue(QualcommEvidence.NAS_IDENTITY_REQUEST).status)
    }

    @Test
    fun devcoredumpIsProvedOnlyByACrashWithADump() {
        val plain = f3(1).copy(modem_crash = ModemCrash(subsystem = "modem"))
        val dump = f3(2).copy(modem_crash = ModemCrash(subsystem = "modem", devcoredump = true))

        assertEquals(emptySet(), QualcommEvidence.capabilitiesOf(plain))
        assertEquals(setOf(QualcommEvidence.MODEM_DEVCOREDUMP), QualcommEvidence.capabilitiesOf(dump))
    }

    @Test
    fun fileStoreKeepsOnlyKnownCapabilitiesAndOneBuildLine() {
        val folder = Files.createTempDirectory("evidence").toFile()
        try {
            val store = FileQualcommEvidenceStore(folder.resolve("evidence.txt"))
            assertNull(store.load())

            store.save(EvidenceRecord("MPSS.TEST.1\nX", setOf(QualcommEvidence.NAS_REJECT, CapabilityId("obs.raw.diag"))))

            assertEquals(EvidenceRecord("MPSS.TEST.1X", setOf(QualcommEvidence.NAS_REJECT)), store.load())
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun decodeSkipsUnknownLinesAndRefusesAFileWithoutABuildLine() {
        val record = FileQualcommEvidenceStore.decode(listOf("build=", "obs.nas.reject", "rm -rf", "obs.raw.diag"))

        assertEquals(EvidenceRecord("", setOf(QualcommEvidence.NAS_REJECT)), record)
        assertNull(FileQualcommEvidenceStore.decode(listOf("obs.nas.reject")))
    }
}
