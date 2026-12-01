package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.fixtures.TestIds
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogAnalyzer
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogState
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.RecentRow
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.CarrierMgmtSession.Kind
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EgressObserved
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import org.junit.Test
import java.io.File

class CarrierRemoteMgmtLogAnalyzerTest {
    private val analyzer = CarrierRemoteMgmtLogAnalyzer()

    @Test
    fun `a tick has no time-based work so there is no deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private var seq = 0L

    private fun run(events: List<NormalizedEvent>, ctx: SimContext = simContext()): List<Finding> {
        var state = analyzer.initialState()
        val findings = mutableListOf<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun at(s: Long, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM): NormalizedEvent {
        seq++
        return NormalizedEvent(seq = seq, ts_elapsed_ns = s * SECOND, sim = 0, confidence = confidence, backend = "aosp")
    }

    private fun session(s: Long, kind: Kind, trusted: Boolean = false, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM) =
        at(s, confidence).copy(carrier_mgmt_session = CarrierMgmtSession(kind = kind, network_trusted = trusted))

    private fun egress(
        s: Long,
        uid: Int,
        port: Int = 80,
        host: String = "dm.example.net",
        packageName: String = "",
        protocol: EgressObserved.Protocol = EgressObserved.Protocol.PROTOCOL_TCP,
        cleartext: Boolean = false,
    ) = at(s).copy(
        egress_observed = EgressObserved(uid = uid, package_ = packageName, host = host, port = port, protocol = protocol, cleartext_http = cleartext),
    )

    private fun privilege(s: Long, packageName: String) = at(s).copy(carrier_privilege_observed = CarrierPrivilegeObserved(package_ = packageName))

    private fun ims(s: Long, tech: ImsStatus.Tech, trusted: Boolean, registered: Boolean = true) = at(s).copy(
        ims_status = ImsStatus(registered = registered, tech = tech, wifi_ssid_hash = TestIds.hash("wifi-a"), wifi_trusted = trusted),
    )

    @Test
    fun aCarrierConfigPushIsRecordedAsInformation() {
        val finding = run(listOf(session(1, Kind.KIND_CARRIER_CONFIG_PUSH))).single()

        assertThat(finding.reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.formatArgs)
            .containsExactly(FindingFormatArg.Token("carrier"), FindingFormatArg.Token("carrier_config"))
            .inOrder()
    }

    private fun push(s: Long, vararg keys: String, total: Int = keys.size) = at(s).copy(
        carrier_mgmt_session = CarrierMgmtSession(
            kind = Kind.KIND_CARRIER_CONFIG_PUSH,
            config_changes = keys.map { CarrierMgmtSession.ConfigChange(key = it, before = "true", after = "false") },
            config_changes_total = total,
        ),
    )

    @Test
    fun aCarrierConfigPushRecordsEachChangedKeyAsATag() {
        val finding = run(listOf(push(1, "carrier_volte_available_bool", "imssms_retry_count_int"))).single()

        assertThat(finding.reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED)
        assertThat(finding.tags).containsExactly(
            "carrier_remote_mgmt_log.key.carrier_volte_available_bool",
            "carrier_remote_mgmt_log.key.imssms_retry_count_int",
        ).inOrder()
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Token("carrier"), FindingFormatArg.Token("carrier_config")).inOrder()
    }

    @Test
    fun aCutKeyListIsMarkedAndBadKeysAreSkipped() {
        val finding = run(listOf(push(1, "a_bool", "bad key", total = 40))).single()
        assertThat(finding.tags).containsExactly("carrier_remote_mgmt_log.key.a_bool", CarrierRemoteMgmtLogAnalyzer.TAG_KEYS_CUT).inOrder()
    }

    @Test
    fun aPushWithOtherChangesWithinOneMinuteIsANewRowAndTheSameChangesAreNot() {
        val findings = run(listOf(push(1, "a_bool"), push(10, "a_bool"), push(20, "b_bool")))
        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun aFlagThatChangesBackWithinOneMinuteIsANewRow() {
        fun flip(s: Long, before: String, after: String) = at(s).copy(
            carrier_mgmt_session = CarrierMgmtSession(
                kind = Kind.KIND_CARRIER_CONFIG_PUSH,
                config_changes = listOf(CarrierMgmtSession.ConfigChange(key = "carrier_volte_available_bool", before = before, after = after)),
                config_changes_total = 1,
            ),
        )
        val findings = run(listOf(flip(1, "false", "true"), flip(10, "false", "true"), flip(20, "true", "false")))

        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L).inOrder()
        assertThat(findings.first().tags).containsExactly("carrier_remote_mgmt_log.key.carrier_volte_available_bool")
    }

    @Test
    fun repeatedConfigBroadcastsWithinOneMinuteMakeOneRow() {
        val findings = run(
            listOf(
                session(1, Kind.KIND_CARRIER_CONFIG_PUSH),
                session(30, Kind.KIND_CARRIER_CONFIG_PUSH),
                session(61, Kind.KIND_CARRIER_CONFIG_PUSH),
            ),
        )

        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L).inOrder()
    }

    @Test
    fun aDeviceManagementSessionIsRecorded() {
        assertThat(run(listOf(session(1, Kind.KIND_OMA_DM))).single().reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_OMA_DM)
    }

    @Test
    fun withdrawnAndUnknownSessionKindsMakeNoRow() {
        assertThat(run(listOf(session(1, Kind.KIND_OMA_CP), session(2, Kind.KIND_VVM), session(3, Kind.KIND_UNSPECIFIED)))).isEmpty()
    }

    @Test
    fun portEightyTrafficFromTheRadioUidIsRecordedWithTheHost() {
        val finding = run(listOf(egress(1, uid = 1001))).single()

        assertThat(finding.reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_CLEARTEXT_HTTP)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.formatArgs)
            .containsExactly(FindingFormatArg.Token("radio"), FindingFormatArg.Token("dm.example.net"))
            .inOrder()
    }

    @Test
    fun systemUidInAnyUserAndCarrierPackagesCount() {
        val findings = run(
            listOf(
                egress(1, uid = 1_001_000),
                egress(2, uid = 10_300, packageName = "org.example.carrier"),
                privilege(3, "org.example.carrier"),
                egress(4, uid = 10_300, packageName = "org.example.carrier"),
            ),
        )

        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 4L).inOrder()
        assertThat(findings.first().formatArgs.first()).isEqualTo(FindingFormatArg.Token("system"))
        assertThat(findings.last().formatArgs.first()).isEqualTo(FindingFormatArg.Token("org.example.carrier"))
    }

    @Test
    fun otherTrafficMakesNoRow() {
        val findings = run(
            listOf(
                egress(1, uid = 10_234),
                egress(2, uid = 1001, port = 443),
                egress(3, uid = 1001, protocol = EgressObserved.Protocol.PROTOCOL_UDP),
                egress(4, uid = -1),
            ),
        )

        assertThat(findings).isEmpty()
    }

    @Test
    fun theCleartextFlagCountsOnAnyPort() {
        assertThat(run(listOf(egress(1, uid = 1000, port = 8080, cleartext = true)))).hasSize(1)
    }

    @Test
    fun aMissingHostShowsAsUnknown() {
        val finding = run(listOf(egress(1, uid = 1000, host = " "))).single()

        assertThat(finding.formatArgs.last()).isEqualTo(FindingFormatArg.Token(CarrierRemoteMgmtLogAnalyzer.UNKNOWN_HOST))
    }

    @Test
    fun trafficRowsAreDeDuplicatedPerUidAndHostForOneHour() {
        val findings = run(
            listOf(
                egress(1, uid = 1001),
                egress(100, uid = 1001, host = "DM.example.net"),
                egress(101, uid = 1001, host = "other.example.net"),
                egress(102, uid = 1000),
                egress(1 + 3600, uid = 1001),
            ),
        )

        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L, 4L, 5L).inOrder()
    }

    @Test
    fun rcsReprovisionWhileRoamingIsUntrusted() {
        val roaming = simContext().copy(roaming = true, servingPlmn = Plmn("001", "02"))

        val finding = run(listOf(session(1, Kind.KIND_RCS_REPROVISION)), roaming).single()

        assertThat(finding.reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_RCS_UNTRUSTED)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
    }

    @Test
    fun rcsReprovisionOverAnUnfamiliarWifiIsUntrusted() {
        val findings = run(listOf(ims(1, ImsStatus.Tech.TECH_IWLAN, trusted = false), session(2, Kind.KIND_RCS_REPROVISION)))

        assertThat(findings.single().reason).isEqualTo(CarrierRemoteMgmtLogAnalyzer.REASON_RCS_UNTRUSTED)
    }

    @Test
    fun rcsReprovisionOnTrustedOrUnknownNetworksMakesNoRow() {
        val roaming = simContext().copy(roaming = true, servingPlmn = Plmn("001", "02"))
        assertThat(run(listOf(session(1, Kind.KIND_RCS_REPROVISION)))).isEmpty()
        assertThat(run(listOf(session(2, Kind.KIND_RCS_REPROVISION, trusted = true)), roaming)).isEmpty()
        assertThat(run(listOf(ims(3, ImsStatus.Tech.TECH_IWLAN, trusted = true), session(4, Kind.KIND_RCS_REPROVISION)))).isEmpty()
        assertThat(
            run(
                listOf(
                    ims(5, ImsStatus.Tech.TECH_IWLAN, trusted = false),
                    ims(6, ImsStatus.Tech.TECH_LTE, trusted = false),
                    session(7, Kind.KIND_RCS_REPROVISION),
                ),
            ),
        ).isEmpty()
        assertThat(run(listOf(session(8, Kind.KIND_RCS_REPROVISION)), simContext().copy(roaming = true, servingPlmn = null))).isEmpty()
    }

    @Test
    fun everyRowIsInformationOnlySoNoRowRequestsANotification() {
        val roaming = simContext().copy(roaming = true, servingPlmn = Plmn("001", "02"))
        val findings = run(
            listOf(
                session(1, Kind.KIND_CARRIER_CONFIG_PUSH),
                session(2, Kind.KIND_OMA_DM),
                session(3, Kind.KIND_RCS_REPROVISION),
                egress(4, uid = 1001),
            ),
            roaming,
        )

        assertThat(findings).hasSize(4)
        assertThat(findings.map { it.incidentType }.toSet()).containsExactly(IncidentType.INFO_ONLY)
        assertThat(findings.map { it.signalClass }.toSet()).containsExactly(SignalClass.WEAK)
        assertThat(analyzer.descriptor.signals.map { it.incidentType }.toSet()).containsExactly(IncidentType.INFO_ONLY)
    }

    @Test
    fun lowOrUnknownConfidenceMakesNoRow() {
        assertThat(
            run(
                listOf(
                    session(1, Kind.KIND_CARRIER_CONFIG_PUSH, confidence = Confidence.CONFIDENCE_LOW),
                    session(2, Kind.KIND_OMA_DM, confidence = Confidence.CONFIDENCE_UNSPECIFIED),
                ),
            ),
        ).isEmpty()
    }

    @Test
    fun aTimeJumpBackClearsTheDeDuplication() {
        assertThat(run(listOf(session(100, Kind.KIND_CARRIER_CONFIG_PUSH), session(50, Kind.KIND_CARRIER_CONFIG_PUSH)))).hasSize(2)
    }

    @Test
    fun otherEventsLeaveTheStateUnchanged() {
        val state = analyzer.initialState()
        val other = at(1).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED))

        assertThat(analyzer.onEvent(other, simContext(), state, SECOND).state).isEqualTo(state)
        assertThat(analyzer.onTick(simContext(), state, SECOND).state).isEqualTo(state)
    }

    @Test
    fun theMemoryIsBounded() {
        val events = (0 until 40).map { egress(it.toLong() + 1, uid = 1001, host = "h$it.example.net") } +
            (0 until 20).map { privilege(100L + it, "org.example.c$it") } +
            privilege(200, " ")
        var state = analyzer.initialState()
        for (event in events) state = analyzer.onEvent(event, simContext(), state, event.ts_elapsed_ns).state

        val decoded = CarrierRemoteMgmtLogState.decode(state)
        assertThat(decoded.recent).hasSize(CarrierRemoteMgmtLogState.MAX_RECENT)
        assertThat(decoded.carrierPackages).hasSize(CarrierRemoteMgmtLogState.MAX_CARRIER_PACKAGES)
        assertThat(decoded.carrierPackages.last()).isEqualTo("org.example.c19")
    }

    @Test
    fun theStateRoundTripsAndABrokenStateStartsOver() {
        val state = CarrierRemoteMgmtLogState(listOf(RecentRow("k", 5)), listOf("org.example.carrier"), true, 9)

        assertThat(CarrierRemoteMgmtLogState.decode(state.encode())).isEqualTo(state)
        assertThat(CarrierRemoteMgmtLogState.decode(state.copy(unfamiliarWifi = null).encode())).isEqualTo(state.copy(unfamiliarWifi = null))
        assertThat(CarrierRemoteMgmtLogState.decode(byteArrayOf(1, 0))).isEqualTo(CarrierRemoteMgmtLogState())
    }

    @Test
    fun tokensForOddHostsNeverThrow() {
        assertThat(CarrierRemoteMgmtLogAnalyzer.tokenOf("very.long.host.name.of.the.carrier.example.net"))
            .isEqualTo(FindingFormatArg.Token("name.of.the.carrier.example.net"))
        assertThat(CarrierRemoteMgmtLogAnalyzer.tokenOf("192.168.100.200")).isEqualTo(FindingFormatArg.Token("192.168.100.200"))
        assertThat(CarrierRemoteMgmtLogAnalyzer.tokenOf("h123456")).isEqualTo(FindingFormatArg.Token("h1234"))
        assertThat(CarrierRemoteMgmtLogAnalyzer.tokenOf("..")).isNull()
    }

    @Test
    fun theDescriptorCopyMatchesTheAsset() {
        val asset = File("src/main/assets/analyzers/carrier-remote-mgmt-log.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(CarrierRemoteMgmtLogAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun withoutTheBootModuleTheTrafficPartShowsItsReason() {
        val descriptor = analyzer.descriptor
        val available = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "needs the boot module", null, AvailabilityConfidence.PROBED)
        val caps = mapOf(CapabilityId("obs.carrier.mgmt") to available, CapabilityId("obs.egress.nflog") to missing)

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).doesNotContain(BlockReason.CAPABILITY_UNAVAILABLE)
        assertThat(descriptor.optional).contains(CapabilityId("obs.egress.nflog"))
        assertThat(descriptor.unavailable.first().reason.value).isEqualTo("@string/carrier_remote_mgmt_log_na_module")
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
