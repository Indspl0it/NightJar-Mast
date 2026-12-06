package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.app.wiring.detection.DetectionRuntime
import dev.nightjar.mast.app.wiring.health.BridgeHealthSources
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownHealthRules
import dev.nightjar.mast.ui.health.state.modemdown.ModemDownView
import dev.nightjar.mast.ui.health.state.modemdown.ModemTableState
import dev.nightjar.mast.app.wiring.health.RegistryHealthFeed
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailabilityState
import dev.nightjar.mast.backend.bridgeclient.health.DiagPresence
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.detection.health.registry.PipelineHealthRegistry
import kotlinx.coroutines.flow.first
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.core.api.read.CheckState
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.core.api.read.SimStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityRequirement
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.registry.capability.CapabilityRegistry
import dev.nightjar.mast.research.nv.EfsFailure
import dev.nightjar.mast.research.nv.EfsReadException
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ReadModelLogicTest {

    private val sim0 = SimSlot(0)
    private val up = view(BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED, diag = DiagPresence.PRESENT))
    private val noRoot = view(BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED))
    private val initial = view(BridgeAvailability.INITIAL)
    private val noDiag = view(BridgeAvailability(BridgeAvailabilityState.NO_DIAG, rootCheck = RootCheck.GRANTED))

    /**
     * The monitoring view that the health feed gives for [availability]: the same rule as Health.
     * [androidLive] adds a live detector component (the Android signals still run).
     */
    private fun view(availability: BridgeAvailability, androidLive: Boolean = false): RegistryHealthFeed.MonitoringView =
        RegistryHealthFeed.viewOf(registryOf(availability, androidLive).statuses.value)

    private fun registryOf(availability: BridgeAvailability, androidLive: Boolean): PipelineHealthRegistry {
        val registry = PipelineHealthRegistry { 0L }
        BridgeHealthSources.report(registry, availability)
        if (androidLive) registry.report(DetectionRuntime.HEALTH_COMPONENT, PipelineHealth(SourceState.LIVE))
        return registry
    }
    private val lteSim = SimStatus(sim = sim0, netType = NetType.NET_TYPE_LTE, encrypted = true, inService = true)

    /**
     * The families that the capability registry makes capable without the modem log (no root or no
     * DIAG): the bridge absence probes make every modem log capability unavailable.
     */
    private val withoutModemLog = CheckKind.entries.toSet() -
        setOf(CheckKind.IDENTITY_REQUESTS, CheckKind.LOCATION_REQUESTS, CheckKind.MODEM)

    private fun incident(id: Long, type: IncidentType, verdict: Verdict, startMs: Long) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = setOf(sim0),
        cells = emptyList(),
        startNs = 0L,
        endNs = 0L,
        startEpochMs = startMs,
        endEpochMs = startMs,
        open = true,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    @Test
    fun theStrongestOpenIncidentLeadsAndFlagsItsCheck() {
        val weak = incident(1, IncidentType.SIM_ID_REQUESTED, Verdict.WORTH_A_LOOK, 10)
        val strong = incident(2, IncidentType.FORCED_2G, Verdict.LIKELY_ATTACK, 5)

        val summary = StoreVerdictFeed.summarize(listOf(weak, strong), listOf(lteSim), up, 99)

        assertThat(summary.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(summary.leadIncident).isEqualTo(IncidentId(2))
        assertThat(summary.checks.first { it.kind == CheckKind.NETWORK_TYPE }.state).isEqualTo(CheckState.FLAGGED)
        assertThat(summary.checks.first { it.kind == CheckKind.IDENTITY_REQUESTS }.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(summary.monitoring).isEqualTo(MonitoringState.LIVE)
    }

    @Test
    fun theEncryptionCheckReadsClearWhenTheCipherStateIsUnknownAndTheModemDataIsLive() {
        val unknown = lteSim.copy(encrypted = null)
        val clear = StoreVerdictFeed.summarize(emptyList(), listOf(unknown), up, 1)
        assertThat(clear.checks.first { it.kind == CheckKind.ENCRYPTION }.state).isEqualTo(CheckState.CLEAR)

        val off = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim.copy(encrypted = false)), up, 1)
        assertThat(off.checks.first { it.kind == CheckKind.ENCRYPTION }.state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun withoutTheBridgeDiagChecksAreNotSeenNeverClear() {
        val noRootAndroidLive = view(BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED), androidLive = true)
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim), noRootAndroidLive, 1, capable = withoutModemLog)

        assertThat(summary.verdict).isNull()
        // No root while the Android signals still run: Limited, the same word as Health.
        assertThat(summary.monitoring).isEqualTo(MonitoringState.DEGRADED)
        assertThat(summary.checks.first { it.kind == CheckKind.IDENTITY_REQUESTS }.state).isEqualTo(CheckState.NOT_SEEN)
        // The framework radio data is real: the network type check still shows it.
        assertThat(summary.checks.first { it.kind == CheckKind.NETWORK_TYPE }.state).isEqualTo(CheckState.CLEAR)
    }

    @Test
    fun aLostBridgeIsLimitedWhileOtherPartsRunAndNotWatchingWhenNothingRuns() {
        val stopped = BridgeAvailability(BridgeAvailabilityState.STOPPED, rootCheck = RootCheck.GRANTED)
        val refused = BridgeAvailability(BridgeAvailabilityState.REFUSED, rootCheck = RootCheck.GRANTED)
        val down = BridgeAvailability(BridgeAvailabilityState.DOWN, rootCheck = RootCheck.GRANTED)
        val noRootState = BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED)
        for (availability in listOf(refused, down, noRootState)) {
            assertWithMessage(availability.state.name)
                .that(view(availability, androidLive = true).monitoring).isEqualTo(MonitoringState.DEGRADED)
            assertWithMessage(availability.state.name)
                .that(view(availability, androidLive = false).monitoring).isEqualTo(MonitoringState.BLIND)
        }
        // The user stopped the monitor: Not watching by choice, also while the Android signals run.
        assertThat(view(stopped, androidLive = true).monitoring).isEqualTo(MonitoringState.BLIND)
        assertThat(view(stopped, androidLive = false).monitoring).isEqualTo(MonitoringState.BLIND)
        // A connecting bridge stays starting, with or without other live parts.
        val connecting = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)
        assertThat(view(connecting, androidLive = true).monitoring).isEqualTo(MonitoringState.STARTING)
    }

    @Test
    fun theBannersFollowTheRealMonitoringRule() = runTest {
        val down = BridgeAvailability(BridgeAvailabilityState.DOWN, rootCheck = RootCheck.GRANTED)
        val connecting = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)
        val noDiagState = BridgeAvailability(BridgeAvailabilityState.NO_DIAG, rootCheck = RootCheck.GRANTED)
        val noRootState = BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED)
        suspend fun status(availability: BridgeAvailability, androidLive: Boolean) =
            RegistryHealthFeed(registryOf(availability, androidLive), { 0L }).health().first()

        // Nothing runs: the same "Monitoring limited" banner with the restart; there is no separate not-monitored state.
        assertThat(ModemDownHealthRules.view(status(down, androidLive = false), ModemTableState.MATCHED))
            .isEqualTo(ModemDownView.LinkStopped)
        // The bridge stopped but the Android signals run: "Monitoring limited", still with the restart.
        assertThat(ModemDownHealthRules.view(status(down, androidLive = true), ModemTableState.MATCHED))
            .isEqualTo(ModemDownView.LinkStopped)
        // Connecting, no DIAG and no root: no modem banner.
        for (availability in listOf(connecting, noDiagState, noRootState)) {
            for (androidLive in listOf(false, true)) {
                val health = status(availability, androidLive)
                assertWithMessage("${availability.state} $androidLive")
                    .that(ModemDownHealthRules.view(health, ModemTableState.MATCHED)).isNull()
            }
        }
    }

    @Test
    fun aPhoneWithoutDiagIsLiveButCannotSeeIdentityRequests() {
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim), noDiag, 1, capable = withoutModemLog)

        assertThat(summary.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(summary.checks.first { it.kind == CheckKind.IDENTITY_REQUESTS }.state).isEqualTo(CheckState.NOT_SEEN)
        assertThat(summary.checks.first { it.kind == CheckKind.NETWORK_TYPE }.state).isEqualTo(CheckState.CLEAR)
    }

    @Test
    fun statusAndHealthGiveTheSameMonitoringWordForEveryBridgeState() = runTest {
        val states = listOf(
            BridgeAvailability.INITIAL,
            BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED, diag = DiagPresence.PRESENT),
            BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED, diag = DiagPresence.UNKNOWN),
            BridgeAvailability(BridgeAvailabilityState.UP, rootCheck = RootCheck.GRANTED, diag = DiagPresence.ABSENT),
            BridgeAvailability(BridgeAvailabilityState.NO_DIAG, rootCheck = RootCheck.GRANTED),
            BridgeAvailability(BridgeAvailabilityState.NO_ROOT, rootCheck = RootCheck.DENIED),
            BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED),
            BridgeAvailability(BridgeAvailabilityState.DOWN, rootCheck = RootCheck.GRANTED),
            BridgeAvailability(BridgeAvailabilityState.STOPPED, rootCheck = RootCheck.GRANTED),
        )
        for (availability in states) {
            for (androidLive in listOf(false, true)) {
                val feed = RegistryHealthFeed(registryOf(availability, androidLive), { 0L })
                val case = "${availability.state} androidLive=$androidLive"

                val health = feed.health().first().monitoring
                val status = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim), feed.monitoringView().first(), 1).monitoring

                assertWithMessage(case).that(status).isEqualTo(health)
                assertWithMessage(case).that(feed.monitoring().first()).isEqualTo(health)
            }
        }
    }

    @Test
    fun noDataIsBlindOrStartingAndEveryCheckIsNotSeen() {
        val blind = StoreVerdictFeed.summarize(emptyList(), emptyList(), noRoot, 1, capable = withoutModemLog)
        assertThat(blind.monitoring).isEqualTo(MonitoringState.BLIND)
        assertThat(blind.checks.map { it.state }.toSet()).containsExactly(CheckState.NOT_SEEN)

        val starting = StoreVerdictFeed.summarize(emptyList(), emptyList(), initial, 1)
        assertThat(starting.monitoring).isEqualTo(MonitoringState.STARTING)
    }

    @Test
    fun radioDataBeforeTheBridgeStateIsKnownIsStartingNotAFault() {
        val unknown = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim), initial, 1)
        assertThat(unknown.monitoring).isEqualTo(MonitoringState.STARTING)

        val connecting = view(BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED))
        val starting = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim), connecting, 1)
        assertThat(starting.monitoring).isEqualTo(MonitoringState.STARTING)
        // The radio data is real: the radio checks show it. The DIAG checks wait for the bridge.
        assertThat(starting.checks.first { it.kind == CheckKind.NETWORK_TYPE }.state).isEqualTo(CheckState.CLEAR)
        assertThat(starting.checks.first { it.kind == CheckKind.IDENTITY_REQUESTS }.state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun withTheBridgeUpDiagChecksAreClearAlsoWhenNoCipheringReportCame() {
        // Two registered SIMs, no ciphering report yet: the state of the reference phone.
        val sims = listOf(
            SimStatus(sim = sim0, netType = NetType.NET_TYPE_NR_SA, encrypted = null, inService = true),
            SimStatus(sim = SimSlot(1), netType = NetType.NET_TYPE_NR_SA, encrypted = null, inService = true),
        )

        val summary = StoreVerdictFeed.summarize(emptyList(), sims, up, 1)

        assertThat(summary.monitoring).isEqualTo(MonitoringState.LIVE)
        assertThat(summary.checks.first { it.kind == CheckKind.IDENTITY_REQUESTS }.state).isEqualTo(CheckState.CLEAR)
        assertThat(summary.checks.first { it.kind == CheckKind.NETWORK_TYPE }.state).isEqualTo(CheckState.CLEAR)
        // A 4G or 5G radio often names no cipher algorithm: unknown is not a fault while the modem data is live.
        assertThat(summary.checks.first { it.kind == CheckKind.ENCRYPTION }.state).isEqualTo(CheckState.CLEAR)
    }

    @Test
    fun encryptionIsClearOnlyWhenNoSimReportsItOff() {
        val off = lteSim.copy(sim = SimSlot(1), encrypted = false)
        val summary = StoreVerdictFeed.summarize(emptyList(), listOf(lteSim, off), up, 1)
        assertThat(summary.checks.first { it.kind == CheckKind.ENCRYPTION }.state).isEqualTo(CheckState.NOT_SEEN)
    }

    @Test
    fun aRequirementNeedsEveryAllAndOneAny() = runTest {
        val a = CapabilityCatalog.entries[0].id
        val b = CapabilityCatalog.entries[1].id
        val merged = CapabilityRegistry().availability.value
        assertThat(RegistryProtectionStateReader.met(CapabilityRequirement(), merged)).isTrue()
        assertThat(RegistryProtectionStateReader.met(CapabilityRequirement(all = setOf(a)), merged)).isFalse()
        assertThat(RegistryProtectionStateReader.met(CapabilityRequirement(any = setOf(a, b)), emptyMap())).isFalse()
    }

    private fun listing(vararg entries: Pair<Int, String>): ByteArray {
        val buffer = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(entries.size).putInt(0).put(0)
        for ((type, name) in entries) {
            buffer.put(type.toByte())
            repeat(5) { buffer.putInt(if (it == 1) 4 else 0) }
            val bytes = name.toByteArray()
            buffer.put(bytes.size.toByte()).put(bytes)
        }
        return buffer.array().copyOf(buffer.position())
    }

    @Test
    fun aListingParsesFilesAndFolders() {
        val entries = BridgeEfsReader.parseListing("/nv", listing(0 to "item", 1 to "item_files"))!!
        assertThat(entries.map { it.path }).containsExactly("/nv/item", "/nv/item_files").inOrder()
        assertThat(entries[0].size).isEqualTo(4L)
        assertThat(entries[1].isDirectory).isTrue()
        assertThat(entries[1].size).isNull()
    }

    @Test
    fun aBrokenListingIsRejectedAndABadNameIsSkipped() {
        assertThat(BridgeEfsReader.parseListing("/", ByteArray(3))).isNull()
        val cut = listing(0 to "item")
        assertThat(BridgeEfsReader.parseListing("/", cut.copyOf(cut.size - 2))).isNull()
        assertThat(BridgeEfsReader.parseListing("/", listing(0 to "a/b", 0 to "ok"))!!.map { it.name }).containsExactly("ok")
    }

    @Test
    fun theQmiClientSendsEncodedTlvsAndReturnsTheResponse() = runTest {
        var sent: ByteArray? = null
        val client = BridgeQmiClient { service, message, tlvs ->
            assertThat(service).isEqualTo(3)
            assertThat(message).isEqualTo(0x24)
            sent = tlvs
            CommandOutcome.Success(byteArrayOf(2, 4, 0, 0, 0, 0, 0))
        }
        val reply = client.request(3, 0x24, listOf(dev.nightjar.mast.research.qmi.Tlv(1, byteArrayOf(9))))
        assertThat(sent!!.toList()).containsExactly(1.toByte(), 1.toByte(), 0.toByte(), 9.toByte()).inOrder()
        assertThat(reply).hasLength(7)
        val refused = BridgeQmiClient { _, _, _ -> CommandOutcome.Failed("message_not_allowed") }
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { refused.request(3, 1, emptyList()) } }
    }

    @Test
    fun aRefusedCommandThrows() = runTest {
        val reader = BridgeEfsReader(list = { CommandOutcome.Timeout }, read = { _, _ -> CommandOutcome.Unsupported })
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { reader.list("/") } }
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { reader.read("/nv/x", 4) } }
        assertThrows(IOException::class.java) { kotlinx.coroutines.runBlocking { reader.list("../x") } }
    }

    @Test
    fun aFailedEfsCommandThrowsItsReason() {
        fun failureOf(outcome: CommandOutcome): EfsFailure {
            val reader = BridgeEfsReader(list = { outcome }, read = { _, _ -> outcome })
            val thrown = assertThrows(EfsReadException::class.java) { kotlinx.coroutines.runBlocking { reader.list("/") } }
            return thrown.failure
        }
        assertThat(failureOf(CommandOutcome.Refused(RefuseReason.NOT_ALLOW_LISTED, "path_not_allowed")))
            .isEqualTo(EfsFailure.NOT_ALLOWED)
        assertThat(failureOf(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "diag_refused")))
            .isEqualTo(EfsFailure.NOT_ALLOWED)
        assertThat(failureOf(CommandOutcome.Refused(RefuseReason.NOT_AVAILABLE, "not_connected")))
            .isEqualTo(EfsFailure.NO_ANSWER)
        assertThat(failureOf(CommandOutcome.Timeout)).isEqualTo(EfsFailure.NO_ANSWER)
        assertThat(failureOf(CommandOutcome.Failed("modem_unavailable"))).isEqualTo(EfsFailure.NO_ANSWER)
        assertThat(failureOf(CommandOutcome.Unsupported)).isEqualTo(EfsFailure.NOT_SUPPORTED)
        assertThat(failureOf(CommandOutcome.Failed("modem_rejected"))).isEqualTo(EfsFailure.MODEM_REFUSED)
        assertThat(failureOf(CommandOutcome.Failed("modem_errno"))).isEqualTo(EfsFailure.MODEM_REFUSED)
        assertThat(failureOf(CommandOutcome.Failed("not_found"))).isEqualTo(EfsFailure.NOT_FOUND)
        assertThat(failureOf(CommandOutcome.Failed("read_failed"))).isEqualTo(EfsFailure.FAILED)
        assertThat(failureOf(CommandOutcome.Success(ByteArray(3)))).isEqualTo(EfsFailure.FAILED)
    }
}
