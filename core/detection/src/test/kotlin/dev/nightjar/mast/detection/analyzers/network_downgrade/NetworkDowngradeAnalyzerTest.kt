package dev.nightjar.mast.detection.analyzers.network_downgrade

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.RegistrationState
import org.junit.Test
import kotlin.random.Random

class NetworkDowngradeAnalyzerTest {
    private val analyzer = NetworkDowngradeAnalyzer()
    private val ev = Events()

    /** Two minutes of NR at [rsrp] on [sim], one sample every 10 s, ending just before [moveAt]. */
    private fun goodNr(lane: Lane, moveAt: Long, rsrp: Int = -85, sim: Int = 0, type: NetType = NetType.NET_TYPE_NR_SA) {
        var at = moveAt - 130 * SECOND_NS
        while (at < moveAt) {
            lane.feed(ev.cell(at, type, rsrp, sim = sim))
            at += 10 * SECOND_NS
        }
    }

    private val moveAt = BASE_NS + 300 * SECOND_NS

    @Test
    fun `signal samples set no deadline because a tick only drops them`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), BASE_NS)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), BASE_NS)).isNull()

        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        val state = lane.stateBytes()
        assertThat(NetworkDowngradeState.decode(state).samples).isNotEmpty()
        assertThat(analyzer.nextDeadlineNs(state, moveAt)).isNull()
    }

    @Test
    fun `a drop from good NR to GSM with no own change is a medium finding`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        val found = lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))

        val finding = found.single()
        assertThat(finding.reason).isEqualTo(NetworkDowngradeAnalyzer.REASON_2G)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
        assertThat(finding.evidenceSeqs).hasSize(2)
        assertThat(finding.tags).containsExactly("downgrade")
    }

    @Test
    fun `a drop to GSM shares the phenomenon of the unsecured redirect`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        val finding = lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM)).single()
        assertThat(finding.phenomenon).isEqualTo("downgrade.to_geran")
    }

    @Test
    fun `a change by the user or by NightJar gives no finding`() {
        for (reason in listOf(NetTypeChanged.Reason.REASON_USER_POLICY, NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION)) {
            val lane = Lane(analyzer)
            goodNr(lane, moveAt)
            assertWithMessage("$reason").that(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM, reason))).isEmpty()
        }
    }

    @Test
    fun `an enforcement event shortly before, or a transaction still open, explains the move`() {
        val committed = Lane(analyzer)
        goodNr(committed, moveAt)
        committed.feed(ev.enforcement(moveAt - 30 * SECOND_NS, 7L, EnforcementEvent.Phase.PHASE_COMMITTED))
        assertThat(committed.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        val open = Lane(analyzer)
        open.feed(ev.enforcement(moveAt - 250 * SECOND_NS, 8L, EnforcementEvent.Phase.PHASE_BEGIN))
        goodNr(open, moveAt)
        assertThat(open.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // A device-wide enforcement event counts for every SIM.
        val device = Lane(analyzer)
        goodNr(device, moveAt)
        device.feed(ev.enforcement(moveAt - 10 * SECOND_NS, 9L, EnforcementEvent.Phase.PHASE_APPLIED, sim = -1))
        assertThat(device.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // A finished transaction long before does not explain a later move.
        val old = Lane(analyzer)
        old.feed(ev.enforcement(moveAt - 290 * SECOND_NS, 10L, EnforcementEvent.Phase.PHASE_BEGIN))
        old.feed(ev.enforcement(moveAt - 280 * SECOND_NS, 10L, EnforcementEvent.Phase.PHASE_COMMITTED))
        goodNr(old, moveAt)
        assertThat(old.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).hasSize(1)
    }

    @Test
    fun `a transaction whose end was lost stops hiding moves after the bound`() {
        val lane = Lane(analyzer)
        // The begin arrives, the end is lost. 14 minutes later a real forced 2G move comes.
        lane.feed(ev.enforcement(moveAt - 250 * SECOND_NS, 11L, EnforcementEvent.Phase.PHASE_BEGIN))
        val lateMove = moveAt + 600 * SECOND_NS
        goodNr(lane, lateMove)
        assertThat(lane.feed(ev.netType(lateMove, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).hasSize(1)
    }

    @Test
    fun `unknown inputs give no finding`() {
        // No RSRP history.
        val noHistory = Lane(analyzer)
        noHistory.feed(ev.registration(moveAt - 200 * SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, NetType.NET_TYPE_NR_SA))
        assertThat(noHistory.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // A weak sample in the minute before.
        val weak = Lane(analyzer)
        goodNr(weak, moveAt)
        weak.feed(ev.cell(moveAt - 5 * SECOND_NS, NetType.NET_TYPE_NR_SA, -112))
        assertThat(weak.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // The own-change state is not known yet: the analyzer watched for less than two minutes.
        val young = Lane(analyzer)
        young.feed(ev.cell(moveAt - 50 * SECOND_NS, NetType.NET_TYPE_NR_SA, -85))
        young.feed(ev.cell(moveAt - 10 * SECOND_NS, NetType.NET_TYPE_NR_SA, -85))
        assertThat(young.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // A trigger below medium confidence.
        val low = Lane(analyzer)
        goodNr(low, moveAt)
        assertThat(low.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()

        // An unknown target, and an unknown source after a loss of service.
        val unknown = Lane(analyzer)
        goodNr(unknown, moveAt)
        assertThat(unknown.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_UNSPECIFIED))).isEmpty()
        val lost = Lane(analyzer)
        goodNr(lost, moveAt)
        lost.feed(ev.registration(moveAt - SECOND_NS, RegistrationState.State.STATE_SEARCHING, NetType.NET_TYPE_UNSPECIFIED))
        assertThat(lost.feed(ev.netType(moveAt, NetType.NET_TYPE_UNSPECIFIED, NetType.NET_TYPE_GSM))).isEmpty()

        // The reason no service: no signal check finding. The operator 2G check reads every change
        // to GSM with a known reason, so it reports this one.
        val noService = Lane(analyzer)
        goodNr(noService, moveAt)
        assertThat(
            noService.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM, NetTypeChanged.Reason.REASON_NO_SERVICE))
                .map { it.reason },
        ).containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
    }

    @Test
    fun `a loss of service clears the signal history and the next change cannot claim the old type`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt, type = NetType.NET_TYPE_LTE)
        lane.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NONE, NetTypeChanged.Reason.REASON_NO_SERVICE))
        val state = NetworkDowngradeState.decode(lane.stateBytes())
        assertThat(state.samples).isEmpty()
        assertThat(state.netType).isEqualTo(0)
        // The change to GSM 25 seconds later still names LTE as its start type.
        val found = lane.feed(ev.netType(moveAt + 25 * SECOND_NS, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM))
        assertThat(found.map { it.reason }).doesNotContain(NetworkDowngradeAnalyzer.REASON_2G)
        assertThat(found).isEmpty()

        // After the SIM reports LTE again with good signal, a drop counts as usual.
        val back = moveAt + 400 * SECOND_NS
        lane.feed(ev.netType(back - 200 * SECOND_NS, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE))
        goodNr(lane, back, type = NetType.NET_TYPE_LTE)
        assertThat(lane.feed(ev.netType(back, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM)).map { it.reason })
            .containsExactly(NetworkDowngradeAnalyzer.REASON_2G)
    }

    @Test
    fun `a no-service change straight to GSM records GSM and gives no signal finding`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt, type = NetType.NET_TYPE_LTE)
        val found = lane.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetTypeChanged.Reason.REASON_NO_SERVICE))
        // The signal check ignores it; the operator 2G check still reports a change to GSM.
        assertThat(found.map { it.reason }).containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
        val state = NetworkDowngradeState.decode(lane.stateBytes())
        assertThat(state.netType).isEqualTo(NetType.NET_TYPE_GSM.value)
        assertThat(state.samples).isEmpty()
    }

    @Test
    fun `without a loss of service the from field of the first change gives the start type`() {
        // The first change after start: the stored type is not set, but no service was lost.
        // Serving cell samples that do not say the cell is registered do not set the stored type.
        val lane = Lane(analyzer)
        var at = moveAt - 130 * SECOND_NS
        while (at < moveAt) {
            lane.feed(ev.cell(at, NetType.NET_TYPE_LTE, -85, registered = false))
            at += 10 * SECOND_NS
        }
        assertThat(NetworkDowngradeState.decode(lane.stateBytes()).netType).isEqualTo(0)
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM)).map { it.reason })
            .containsExactly(NetworkDowngradeAnalyzer.REASON_2G)
    }

    @Test
    fun `the service-lost flag is set by each kind of loss and ends at the next known type`() {
        val byReason = Lane(analyzer)
        byReason.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NONE, NetTypeChanged.Reason.REASON_NO_SERVICE))
        assertThat(NetworkDowngradeState.decode(byReason.stateBytes()).serviceLost).isTrue()

        val byNone = Lane(analyzer)
        byNone.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_NONE))
        assertThat(NetworkDowngradeState.decode(byNone.stateBytes()).serviceLost).isTrue()

        val byRegistration = Lane(analyzer)
        byRegistration.feed(ev.registration(moveAt, RegistrationState.State.STATE_SEARCHING, NetType.NET_TYPE_UNSPECIFIED))
        assertThat(NetworkDowngradeState.decode(byRegistration.stateBytes()).serviceLost).isTrue()
        byRegistration.feed(ev.registration(moveAt + SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, NetType.NET_TYPE_LTE))
        val back = NetworkDowngradeState.decode(byRegistration.stateBytes())
        assertThat(back.serviceLost).isFalse()
        assertThat(back.netType).isEqualTo(NetType.NET_TYPE_LTE.value)

        // A no-service change that names a known target is not a loss.
        val toGsm = Lane(analyzer)
        toGsm.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetTypeChanged.Reason.REASON_NO_SERVICE))
        assertThat(NetworkDowngradeState.decode(toGsm.stateBytes()).serviceLost).isFalse()
    }

    @Test
    fun `the last roaming registration covers a stale context roaming flag`() {
        // The context reads the stale roaming flag as home (simContext has roaming false).
        val lane = Lane(analyzer)
        lane.feed(ev.registration(moveAt - 60 * SECOND_NS, RegistrationState.State.STATE_REGISTERED_ROAMING, NetType.NET_TYPE_LTE))
        assertThat(NetworkDowngradeState.decode(lane.stateBytes()).lastRoaming).isEqualTo(NetworkDowngradeState.ROAMING_AWAY)
        val abroad = lane.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetTypeChanged.Reason.REASON_RESELECTION))
        assertThat(abroad.map { it.reason }).contains(NetworkDowngradeAnalyzer.REASON_PARTNER_ROAMING)
        assertThat(abroad.map { it.reason }).doesNotContain(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)

        // A loss of service keeps the memory: it does not say the SIM is home.
        lane.feed(ev.registration(moveAt + 10 * SECOND_NS, RegistrationState.State.STATE_SEARCHING, NetType.NET_TYPE_UNSPECIFIED))
        assertThat(NetworkDowngradeState.decode(lane.stateBytes()).lastRoaming).isEqualTo(NetworkDowngradeState.ROAMING_AWAY)

        // Home again: a later move to GSM is "not learned".
        val home = moveAt + 600 * SECOND_NS
        lane.feed(ev.registration(home - 60 * SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, NetType.NET_TYPE_LTE))
        assertThat(
            lane.feed(ev.netType(home, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetTypeChanged.Reason.REASON_RESELECTION)).map { it.reason },
        ).contains(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
    }

    @Test
    fun `the new state fields survive a checkpoint and a bad roaming value never throws`() {
        val state = NetworkDowngradeState(netType = NetType.NET_TYPE_LTE.value, serviceLost = true, lastRoaming = NetworkDowngradeState.ROAMING_AWAY)
        assertThat(NetworkDowngradeState.decode(state.encode())).isEqualTo(state)
        // The roaming value is the last four bytes; a value out of range gives a new state.
        val bad = state.encode()
        bad[bad.size - 1] = 9
        assertThat(NetworkDowngradeState.decode(bad)).isEqualTo(NetworkDowngradeState())
    }

    @Test
    fun `a drop to UMTS is information only`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt, type = NetType.NET_TYPE_LTE)
        val finding = lane.feed(ev.netType(moveAt, NetType.NET_TYPE_LTE, NetType.NET_TYPE_UMTS)).single()
        assertThat(finding.reason).isEqualTo(NetworkDowngradeAnalyzer.REASON_3G)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.incidentType).isEqualTo(IncidentType.NETWORK_DOWNGRADED)
    }

    @Test
    fun `the analyzer is quiet during an emergency call and speaks again after it`() {
        assertThat(analyzer.descriptor.quietDuringEmergencyCall).isTrue()

        val inCall = Lane(analyzer, emergencyCall = true)
        goodNr(inCall, moveAt)
        assertThat(inCall.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // The call context comes from the call-state events of the lane.
        val dialled = Lane(analyzer)
        goodNr(dialled, moveAt)
        dialled.feed(ev.call(moveAt - SECOND_NS, CallStateChanged.State.STATE_ACTIVE, emergency = true))
        assertThat(dialled.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).isEmpty()

        // The call ends: the same drop makes a finding again.
        val ended = Lane(analyzer)
        goodNr(ended, moveAt)
        assertThat(ended.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).hasSize(1)
    }

    @Test
    fun `one move gives one finding, and a new move after LTE gives another`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).hasSize(1)
        // The modem reports the same move.
        assertThat(lane.feed(ev.registration(moveAt + SECOND_NS, RegistrationState.State.STATE_REGISTERED_HOME, NetType.NET_TYPE_GSM)))
            .isEmpty()
        assertThat(lane.feed(ev.netType(moveAt + 2 * SECOND_NS, NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS))).isEmpty()

        val second = moveAt + 600 * SECOND_NS
        lane.feed(ev.netType(second - 200 * SECOND_NS, NetType.NET_TYPE_UMTS, NetType.NET_TYPE_LTE))
        goodNr(lane, second, type = NetType.NET_TYPE_LTE)
        assertThat(lane.feed(ev.netType(second, NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM))).hasSize(1)
    }

    @Test
    fun `a device-wide network type change never moves this SIM`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        assertThat(lane.feed(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM, sim = -1))).isEmpty()
        // The SIM itself still moves later.
        assertThat(lane.feed(ev.netType(moveAt + SECOND_NS, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM))).hasSize(1)
    }

    @Test
    fun `the state survives a checkpoint and a broken state never throws`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        val bytes = lane.stateBytes()
        val restored = NetworkDowngradeState.decode(bytes)
        assertThat(restored.encode()).isEqualTo(bytes)
        assertThat(restored.samples).isNotEmpty()

        val random = Random(7)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 80))
            val step = analyzer.onEvent(ev.netType(moveAt, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_GSM), simContext(), junk, moveAt)
            assertThat(step.findings).isEmpty()
            analyzer.onTick(simContext(), junk, moveAt)
        }
        assertThat(NetworkDowngradeState.decode(byteArrayOf(1, 2, 3))).isEqualTo(NetworkDowngradeState())
    }

    @Test
    fun `ticks drop samples older than the look-back`() {
        val lane = Lane(analyzer)
        goodNr(lane, moveAt)
        lane.tick(moveAt + 10 * 60 * SECOND_NS)
        assertThat(NetworkDowngradeState.decode(lane.stateBytes()).samples).isEmpty()
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = assetDescriptor("network-downgrade")
        val own = analyzer.descriptor
        assertThat(own.id).isEqualTo(asset.id)
        assertThat(own.version).isEqualTo(asset.version)
        assertThat(own.featureId).isEqualTo(asset.featureId)
        assertThat(own.kind).isEqualTo(asset.kind)
        assertThat(own.implementation).isEqualTo(asset.implementation)
        assertThat(own.requires).isEqualTo(asset.requires)
        assertThat(own.optional).isEqualTo(asset.optional)
        assertThat(own.consumes).isEqualTo(asset.consumes)
        assertThat(own.minConfidence).isEqualTo(asset.minConfidence)
        assertThat(own.severityOut).isEqualTo(asset.severityOut)
        assertThat(own.gates).isEqualTo(asset.gates)
        assertThat(own.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
            .isEqualTo(asset.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
        assertThat(own.signals.map { it.incidentType }).isEqualTo(asset.signals.map { it.incidentType })
        assertThat(own.signals.map { it.gates }).isEqualTo(asset.signals.map { it.gates })
        assertThat(own.signals.map { it.strings }).isEqualTo(asset.signals.map { it.strings })
        assertThat(own.signals.map { it.quietDuringEmergencyCall to it.quietDuringCall })
            .isEqualTo(asset.signals.map { it.quietDuringEmergencyCall to it.quietDuringCall })
        assertThat(own.quietDuringEmergencyCall).isEqualTo(asset.quietDuringEmergencyCall)
        assertThat(own.strings).isEqualTo(asset.strings)
        assertThat(own.tiers).isEqualTo(asset.tiers)
        assertThat(analyzer.meta.id).isEqualTo(asset.id)
    }

    @Test
    fun `a missing required capability blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("network-downgrade")
        val available = Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "no_source", null, AvailabilityConfidence.PROBED)
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.net_type.current") to missing,
                CapabilityId("ctx.enforcement.own_net_type_change") to available,
            ),
            reachableConfidence = mapOf("NetTypeChanged" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(
                CapabilityId("obs.net_type.current") to setOf("NetTypeChanged"),
                CapabilityId("ctx.enforcement.own_net_type_change") to setOf("EnforcementEvent"),
            ),
        )
        val blockers = ActivationPlanner.blockersOf(asset, inputs)
        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("network_downgrade_unavailable_")
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(NetworkDowngradeAnalyzer.ID))
        assertThat(all.size).isAtLeast(4)
        // The moved fixtures of the two retired detectors are part of this folder now.
        assertThat(all.map { it.name }).containsAtLeast("sim1_sa_pushed_to_lte", "sa_push_call_eps_fallback", "gsm_while_roaming", "gsm_while_roaming_flag_stale", "no_service_then_gsm")
        for (fixture in all) {
            val lane = laneFor(analyzer, fixture)
            // The call context of the lane follows the call state events of the fixture.
            val found = fixture.events.events.flatMap { event ->
                event.call_state_changed?.let { lane.callActive = it.state.isOngoingCall() }
                lane.feedAll(listOf(event))
            }
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
            fixture.expected.forEach { assertThat(it.analyzer).isEqualTo(NetworkDowngradeAnalyzer.ID) }
        }
    }

    @Test
    fun `the reference captures give no finding on either SIM`() {
        for (name in CORPUS) {
            val events = corpus(name)
            for (sim in 0..1) {
                assertWithMessage("$name SIM $sim").that(Lane(analyzer, sim).feedAll(events)).isEmpty()
            }
        }
    }
}

/** True from the first call state of a call until it is disconnected. */
private fun CallStateChanged.State.isOngoingCall(): Boolean =
    this != CallStateChanged.State.STATE_DISCONNECTED && this != CallStateChanged.State.STATE_UNSPECIFIED
