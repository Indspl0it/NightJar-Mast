package dev.nightjar.mast.detection.analyzers.network_downgrade

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.ReplayWorld
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.runtime.exec.DescriptorFindingLabels
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.GateChecker
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.pipeline
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test

/**
 * The operator 2G check of the network type drop detector, run through the shipped descriptor, the
 * real compiler and one real SIM lane, as the app runs it. The context comes from [ReplayWorld]:
 * the learned 2G presence, roaming and the call state. The gate checker below stands in for the app
 * gate engine. It answers every gate, so a test can see which gates the runtime checks for each
 * reason. Synthetic events only.
 */
class OperatorTwoGCheckTest {
    private val analyzer = NetworkDowngradeAnalyzer()
    private val descriptor = BundledAnalyzers.descriptor(STEM)
    private val redirect = BundledAnalyzers.descriptor(REDIRECT_STEM)
    private val compiled = BundledAnalyzers.compile(STEM, mapOf(NetworkDowngradeAnalyzer.ID to analyzer))
    private var seq = 0L

    private fun change(
        atS: Long,
        to: NetType = NetType.NET_TYPE_GSM,
        reason: NetTypeChanged.Reason = NetTypeChanged.Reason.REASON_RESELECTION,
        from: NetType = NetType.NET_TYPE_LTE,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
        sim: Int = 0,
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atS * SECOND,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = 1_795_200_000_000L + atS * 1000,
        net_type_changed = NetTypeChanged(from_net_type = from, to_net_type = to, reason = reason),
    )

    private fun world(
        presence: TwoGPresence = TwoGPresence.NOT_LEARNED,
        roaming: Boolean = false,
        call: CallActivity = CallActivity.IDLE,
    ) = ReplayWorld(replaySimContext().copy(twoGPresence = presence, roaming = roaming)).also { it.setCallActivity(call) }

    /** Runs [events] on one lane with a tick before each event. */
    private fun run(events: List<NormalizedEvent>, world: ReplayWorld = world()): List<Finding> {
        val lane = pipeline(
            listOf(compiled),
            contexts = world,
            clock = MonotonicClock { world.nowNs },
            factory = FindingFactory(gates = ALL_GATES),
            callContext = world,
        )
        val findings = ArrayList<Finding>()
        for (event in events) {
            if (event.ts_elapsed_ns > world.nowNs) world.nowNs = event.ts_elapsed_ns
            findings += lane.onTick(world.nowNs).findings
            world.observe(event)
            findings += lane.onEvents(listOf(event)).findings
        }
        return findings
    }

    private fun Finding.checked(): List<GateId> = gatesEvaluated.map { it.id }

    private fun Finding.fired(): List<GateId> = gatesEvaluated.filter { it.fired }.map { it.id }

    @Test
    fun `a move to GSM on the home network where 2G is not learned gives on_2g_not_learned, MEDIUM`() {
        val move = change(T)
        val finding = run(listOf(move)).single()
        assertThat(finding.analyzerId).isEqualTo(NetworkDowngradeAnalyzer.ID)
        assertThat(finding.reason).isEqualTo(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORCED_2G)
        assertThat(finding.evidenceSeqs).containsExactly(move.seq)
        assertThat(finding.tags).containsExactly(DescriptorFindingLabels.DOWNGRADE_TAG)
        // The reason has its own card title and summary in the detector strings.
        val strings = BundledAnalyzers.stringNames(NetworkDowngradeAnalyzer.ID)
        val own = descriptor.reasonStrings.getValue(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
        assertThat(strings).containsAtLeast(own.title.key, own.summary.key)
    }

    @Test
    fun `the operator reasons get only their own gates, never the coverage hole or second SIM witness`() {
        val operatorGates = listOf(GateId.ROAMING_FOREIGN_PLMN, GateId.TWO_G_NORMAL_HERE, GateId.ATTACH_WINDOW)
        for (reason in listOf(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED, NetworkDowngradeAnalyzer.REASON_PARTNER_ROAMING)) {
            assertWithMessage(reason).that(descriptor.gatesFor(reason)).containsExactlyElementsIn(operatorGates)
        }
        // The signal check keeps the descriptor-wide gates.
        assertThat(descriptor.gatesFor(NetworkDowngradeAnalyzer.REASON_2G))
            .containsAtLeast(GateId.COVERAGE_HOLE, GateId.SECOND_SIM_WITNESS)
        // The runtime checks only the gates of the reason, although the checker answers every gate.
        val finding = run(listOf(change(T))).single()
        assertThat(finding.checked()).containsExactlyElementsIn(operatorGates)
        assertThat(finding.checked()).containsNoneOf(GateId.COVERAGE_HOLE, GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `a partner GSM cell while roaming gives on_2g_partner_roaming and the roaming gate fires`() {
        val found = run(listOf(change(T)), world(roaming = true))
        assertThat(found.map { it.reason }).containsExactly(NetworkDowngradeAnalyzer.REASON_PARTNER_ROAMING)
        assertThat(found.single().signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(found.single().fired()).contains(GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun `where 2G is normal the check emits nothing`() {
        assertThat(
            run(
                listOf(
                    change(T),
                    change(T + 60, to = NetType.NET_TYPE_LTE, from = NetType.NET_TYPE_GSM),
                    change(T + 120),
                ),
                world(TwoGPresence.TWO_G_NORMAL_HERE),
            ),
        ).isEmpty()
        assertThat(run(listOf(change(T)), world(TwoGPresence.TWO_G_NORMAL_HERE, roaming = true))).isEmpty()
    }

    @Test
    fun `GSM-only set by the user 5 seconds before, then 75 seconds on 2G, gives nothing`() {
        val user = change(T, reason = NetTypeChanged.Reason.REASON_USER_POLICY)
        val camp = change(T + 5)
        assertThat(run(listOf(user, camp, change(T + 80, reason = NetTypeChanged.Reason.REASON_HANDOVER)))).isEmpty()
        // The same for a NightJar action, and for a move to GSM that the user policy itself reports.
        assertThat(run(listOf(change(T, reason = NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION), change(T + 5)))).isEmpty()
        assertThat(run(listOf(change(T, reason = NetTypeChanged.Reason.REASON_USER_POLICY)))).isEmpty()
        // More than 120 seconds after the own change, a move to GSM counts again.
        val later = run(listOf(change(T, reason = NetTypeChanged.Reason.REASON_USER_POLICY), change(T + 121)))
        assertThat(later.map { it.reason }).containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
    }

    @Test
    fun `in an emergency call the check is quiet, and an ordinary call does not quiet it`() {
        assertThat(descriptor.quietDuringEmergencyCallFor(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)).isTrue()
        assertThat(run(listOf(change(T)), world(call = CallActivity.EMERGENCY_CALL))).isEmpty()
        assertThat(run(listOf(change(T)), world(call = CallActivity.CALL)).map { it.reason })
            .containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
        assertThat(run(listOf(change(T)), world(call = CallActivity.IDLE)).map { it.reason })
            .containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
    }

    @Test
    fun `the class is MEDIUM, never STRONG`() {
        for (reason in listOf(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED, NetworkDowngradeAnalyzer.REASON_PARTNER_ROAMING)) {
            assertWithMessage(reason).that(descriptor.signalFor(reason)?.resolvedClass).isEqualTo(SignalClass.MEDIUM)
        }
        val all = run(listOf(change(T))) + run(listOf(change(T, reason = NetTypeChanged.Reason.REASON_REDIRECT))) +
            run(listOf(change(T)), world(roaming = true))
        assertThat(all).hasSize(3)
        for (finding in all) assertWithMessage(finding.reason).that(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
    }

    @Test
    fun `the redirect signal and this check on the same move count as one phenomenon`() {
        val labels = DescriptorFindingLabels(listOf(redirect))
        val theirs = labels.labelFor(redirect.id, "release_to_2g_before_security")?.phenomenon
        val finding = run(listOf(change(T))).single()
        assertThat(finding.phenomenon).isEqualTo(DescriptorFindingLabels.PHENOMENON_TO_GERAN)
        assertThat(theirs).isEqualTo(finding.phenomenon)
        assertThat(finding.signalClass).isNotEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `other network types, an unknown reason and another SIM give nothing, a move at any confidence counts`() {
        assertThat(
            run(
                listOf(
                    change(T, to = NetType.NET_TYPE_UMTS),
                    change(T + 10, to = NetType.NET_TYPE_LTE),
                    change(T + 20, to = NetType.NET_TYPE_NR_SA),
                ),
            ),
        ).isEmpty()
        // An unspecified reason is unknown: it can be a change that the user made.
        assertThat(run(listOf(change(T, reason = NetTypeChanged.Reason.REASON_UNSPECIFIED)))).isEmpty()
        // A device-wide change does not say which SIM moved.
        assertThat(run(listOf(change(T, sim = -1)))).isEmpty()
        // A network type change is a context event: the runtime passes it whatever its confidence.
        for (confidence in listOf(Confidence.CONFIDENCE_LOW, Confidence.CONFIDENCE_UNSPECIFIED)) {
            val found = run(listOf(change(T, confidence = confidence)))
            assertWithMessage(confidence.name).that(found.map { it.reason }).containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
            assertWithMessage(confidence.name).that(found.single().confidence).isEqualTo(Confidence.CONFIDENCE_LOW)
        }
        // A no-service or handover move to GSM still counts.
        for (reason in listOf(NetTypeChanged.Reason.REASON_NO_SERVICE, NetTypeChanged.Reason.REASON_HANDOVER)) {
            assertWithMessage(reason.name)
                .that(run(listOf(change(T, reason = reason))).map { it.reason })
                .containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
        }
    }

    @Test
    fun `an enforcement event shortly before explains the move`() {
        val enforcement = change(T).copy(
            net_type_changed = null,
            enforcement_event = nightjar.contract.v1.EnforcementEvent(
                feature_id = "block_2g",
                action_id = "block_2g_action",
                txn_id = 3L,
                phase = nightjar.contract.v1.EnforcementEvent.Phase.PHASE_COMMITTED,
            ),
        )
        assertThat(run(listOf(enforcement, change(T + 30)))).isEmpty()
        // A finished transaction long before does not explain a later move.
        val old = change(T).copy(
            net_type_changed = null,
            enforcement_event = nightjar.contract.v1.EnforcementEvent(
                feature_id = "block_2g",
                action_id = "block_2g_action",
                txn_id = 4L,
                phase = nightjar.contract.v1.EnforcementEvent.Phase.PHASE_COMMITTED,
            ),
        )
        assertThat(run(listOf(old, change(T + 300))).map { it.reason }).containsExactly(NetworkDowngradeAnalyzer.REASON_NOT_LEARNED)
    }

    private companion object {
        const val STEM = "network-downgrade"
        const val REDIRECT_STEM = "presecurity-redirect"
        const val SECOND = 1_000_000_000L
        const val T = 10_000L

        /**
         * A stand-in for the app gate engine. The roaming and 2G gates follow the guard context, and
         * every other gate answers "fired", so a gate that the runtime checks shows in the finding.
         */
        val ALL_GATES = GateChecker { gates, _, context ->
            gates.map { gate ->
                val fired = when (gate) {
                    GateId.ROAMING_FOREIGN_PLMN -> context.roaming() == true
                    GateId.TWO_G_NORMAL_HERE -> context.twoGNormalHere() == true
                    GateId.ATTACH_WINDOW -> context.attachWindow() == true
                    else -> true
                }
                GateResult(gate, fired, "test_gate_${gate.id}", emptyMap())
            }
        }
    }
}
