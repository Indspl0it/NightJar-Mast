package dev.nightjar.mast.detection.analyzers.good_radio_deregistration.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.Tier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationAnalyzer
import dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationState
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.available
import dev.nightjar.mast.detection.runtime.exec.simContext
import dev.nightjar.mast.detection.runtime.exec.withStatus
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RegistrationState.State
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic test data only: test network 001-01, made-up cells, no identities.

/**
 * Unit tests of the deregistration-with-good-radio analyzer, called directly. The lane is SIM 2
 * (slot 1). Times are in seconds. Every test starts the analyzer at 0 s with a registration, so
 * the first-minute rule does not hide the findings at 100 s and later.
 */
class GoodRadioDeregistrationTest {
    private val analyzer = GoodRadioDeregistrationAnalyzer()
    private var seq = 0L
    private var state = analyzer.initialState()
    private val sim2Context = simContext(SimSlot(SIM_2))

    private fun at(s: Long, sim: Int = SIM_2, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM, source: Source = Source.SOURCE_QMI): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = s * NS,
            sim = sim,
            source = source,
            confidence = confidence,
            backend = "qualcomm",
            ts_wall_ms = BASE_WALL_MS + s * 1_000L,
            schema_minor = 1,
        )
    }

    private fun signal(s: Long, rsrp: Int, serving: Boolean = true, cell: CellKey = CELL, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM) =
        at(s, confidence = confidence).copy(cell_observed = CellObserved(cell = cell, serving = serving, registered = serving, rsrp = rsrp))

    private fun registration(
        s: Long,
        state: State,
        simPresent: Boolean = true,
        dataRegistered: Boolean = false,
        cause: Int? = null,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = at(s, confidence = confidence).copy(
        registration_state = RegistrationState(
            state = state,
            net_type = NetType.NET_TYPE_LTE,
            plmn_mcc = "001",
            plmn_mnc = "01",
            sim_present = simPresent,
            data_registered = dataRegistered,
            detach_cause = cause,
        ),
    )

    private fun reject(s: Long, cause: Int, procedure: RejectReceived.Procedure = RejectReceived.Procedure.PROCEDURE_TAU) = at(s).copy(
        reject_received = RejectReceived(procedure = procedure, cause = cause, net_type = NetType.NET_TYPE_LTE),
    )

    private fun airplane(s: Long, on: Boolean) = at(s, sim = DEVICE, source = Source.SOURCE_FW).copy(
        radio_power_changed = RadioPowerChanged(airplane_mode = on, radio_on = !on, cause = RadioPowerChanged.Cause.CAUSE_USER),
    )

    private fun start(): NormalizedEvent = registration(0, State.STATE_REGISTERED_HOME)

    /** SIM 2 with a strong signal (median -85 dBm) from 100 s to 120 s. */
    private fun goodHistory(): List<NormalizedEvent> = listOf(signal(100, -85), signal(110, -86), signal(120, -84))

    private fun loss(s: Long = 125, state: State = State.STATE_NO_SERVICE, cause: Int? = null) = registration(s, state, cause = cause)

    private fun feed(events: List<NormalizedEvent>, ctx: SimContext = sim2Context): List<Finding> {
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    /**
     * The event that judges a pending loss: a neighbour reading of SIM 2 [JUDGE_AFTER_S] after the
     * last of [events], while the SIM still has no service. It gives no signal history.
     */
    private fun judge(events: List<NormalizedEvent>): NormalizedEvent {
        val lastS = (events.maxOfOrNull { it.ts_elapsed_ns } ?: 0L) / NS
        return signal(lastS + JUDGE_AFTER_S, -70, serving = false)
    }

    /** Starts the analyzer, feeds [events], then the [judge] event, so a loss has lasted long enough. */
    private fun run(events: List<NormalizedEvent>, ctx: SimContext = sim2Context): List<Finding> =
        feed(listOf(start()) + events + judge(events), ctx)

    @Test
    fun `a loss with a strong signal and no network reason makes a medium finding with no cause`() {
        val events = goodHistory() + loss()

        val finding = run(events).single()

        assertThat(finding.reason).isEqualTo("dereg_good_radio")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SERVICE_DROPPED)
        assertThat(finding.sim).isEqualTo(SimSlot(SIM_2))
        // The finding comes with the first event at least 15 s after the loss.
        assertThat(finding.tsElapsedNs).isEqualTo((125L + JUDGE_AFTER_S) * NS)
        assertThat(finding.cellKey).isEqualTo(CELL)
        assertThat(finding.evidenceSeqs).contains(events.last().seq)
        assertThat(finding.formatArgs).isEmpty()
        assertThat(finding.tags).containsExactly("good_radio_deregistration.cause.none")
        assertThat(BundledAnalyzers.stringNames(DETECTOR)).contains("good_radio_deregistration_reason_nocause")
    }

    @Test
    fun `the detach cause of the registration event is the format argument`() {
        val finding = run(goodHistory() + loss(cause = 10)).single()
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Count(10))
        assertThat(finding.tags).containsExactly("good_radio_deregistration.cause.network")
        assertThat(BundledAnalyzers.stringNames(DETECTOR)).contains("good_radio_deregistration_reason_cause")
    }

    @Test
    fun `a network detach does not hide the finding and gives its cause`() {
        val detach = reject(123, cause = 10, procedure = RejectReceived.Procedure.PROCEDURE_DETACH_NW)
        val finding = run(goodHistory() + detach + loss()).single()
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Count(10))
        assertThat(finding.tags).containsExactly("good_radio_deregistration.cause.network", "good_radio_deregistration.network_detach")
    }

    @Test
    fun `a network deregistration with no cause gives the finding with no cause`() {
        val dereg = reject(123, cause = 0, procedure = RejectReceived.Procedure.PROCEDURE_DEREGISTRATION_NW)
        val finding = run(goodHistory() + dereg + loss()).single()
        assertThat(finding.formatArgs).isEmpty()
        assertThat(finding.tags).containsExactly("good_radio_deregistration.cause.none", "good_radio_deregistration.network_detach")
    }

    @Test
    fun `the cause of the registration event wins and a detach cause more than 5 seconds old is not used`() {
        val detach = reject(119, cause = 10, procedure = RejectReceived.Procedure.PROCEDURE_DETACH_NW)
        assertThat(run(goodHistory() + detach + loss()).single().formatArgs).isEmpty()
        state = analyzer.initialState()
        val recent = reject(123, cause = 10, procedure = RejectReceived.Procedure.PROCEDURE_DETACH_NW)
        assertThat(run(goodHistory() + recent + loss(cause = 7)).single().formatArgs).containsExactly(FindingFormatArg.Count(7))
    }

    @Test
    fun `a loss on a suspect cell gives the suspect cell reason with its tag`() {
        val ctx = sim2Context.copy(suspectCells = setOf(CELL.copy(pci = 7)))
        val finding = run(goodHistory() + loss(), ctx).single()
        assertThat(finding.reason).isEqualTo("dereg_good_radio_suspect_cell")
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SERVICE_DROPPED)
        assertThat(finding.tags).contains("suspect_cell")
        assertThat(analyzer.descriptor.signals.map { it.key }).containsExactly("dereg_good_radio", "dereg_good_radio_suspect_cell")
    }

    @Test
    fun `unknown suspect cells or another suspect cell give the plain reason`() {
        assertThat(run(goodHistory() + loss(), sim2Context.copy(suspectCells = null)).single().reason).isEqualTo("dereg_good_radio")
        state = analyzer.initialState()
        val other = sim2Context.copy(suspectCells = setOf(CELL.copy(cell_id = 999)))
        assertThat(run(goodHistory() + loss(), other).single().tags).doesNotContain("suspect_cell")
    }

    @Test
    fun `every kind of loss counts, with the SIM present`() {
        for (lost in listOf(State.STATE_NO_SERVICE, State.STATE_DEREGISTERED, State.STATE_LIMITED_SERVICE, State.STATE_EMERGENCY_ONLY)) {
            state = analyzer.initialState()
            assertWithMessage(lost.name).that(run(goodHistory() + loss(state = lost))).hasSize(1)
        }
    }

    @Test
    fun `a reject two seconds before the loss makes nothing`() {
        assertThat(run(goodHistory() + reject(123, cause = 15) + loss())).isEmpty()
    }

    @Test
    fun `a reject six seconds before the loss is outside the window`() {
        assertThat(run(goodHistory() + reject(119, cause = 15) + loss())).hasSize(1)
    }

    @Test
    fun `a denied registration is not a loss`() {
        assertThat(run(goodHistory() + loss(state = State.STATE_DENIED))).isEmpty()
    }

    @Test
    fun `a mobile data toggle changes only the data registration and makes nothing`() {
        val events = goodHistory() + listOf(
            registration(122, State.STATE_REGISTERED_HOME, dataRegistered = false),
            registration(124, State.STATE_REGISTERED_HOME, dataRegistered = true),
            registration(126, State.STATE_CONNECTED, dataRegistered = true),
        )
        assertThat(run(events)).isEmpty()
    }

    @Test
    fun `the strong signal history is kept after a data toggle`() {
        val events = goodHistory() + registration(122, State.STATE_REGISTERED_HOME, dataRegistered = false) + loss()
        assertThat(run(events)).hasSize(1)
    }

    @Test
    fun `the detach during an airplane mode cycle makes nothing`() {
        // The modem log shows the user detach (user_ps_detach) when airplane mode starts: the
        // radio power change comes first, then the detach and the loss of service.
        val events = goodHistory() + listOf(
            airplane(122, on = true),
            registration(123, State.STATE_DEREGISTERED),
            registration(124, State.STATE_NO_SERVICE),
            airplane(150, on = false),
            registration(155, State.STATE_REGISTERED_HOME),
        )
        assertThat(run(events)).isEmpty()
    }

    @Test
    fun `airplane mode more than a minute before the loss does not hide it`() {
        val events = listOf(airplane(40, on = true), airplane(50, on = false)) + goodHistory() + loss()
        assertThat(run(events)).hasSize(1)
    }

    private fun modemRestart(s: Long) = at(s, sim = DEVICE, source = Source.SOURCE_SYSFS).copy(
        modem_crash = ModemCrash(
            subsystem = "mss",
            from_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
            to_state = ModemCrash.ModemState.MODEM_STATE_OFFLINE,
        ),
    )

    private fun gap(s: Long) = at(s, sim = DEVICE, source = Source.SOURCE_BRIDGE).copy(
        monitoring_gap = MonitoringGap(
            start_elapsed_ns = (s - 20) * NS,
            end_elapsed_ns = s * NS,
            reason = MonitoringGap.Reason.REASON_MODEM_SSR,
        ),
    )

    @Test
    fun `a modem restart just before the loss makes nothing`() {
        assertThat(run(goodHistory() + modemRestart(122) + loss())).isEmpty()
    }

    @Test
    fun `a monitoring gap just before the loss makes nothing`() {
        assertThat(run(goodHistory() + gap(122) + loss())).isEmpty()
    }

    @Test
    fun `a loss after the settle time of a restart with a new strong signal still makes a finding`() {
        val events = goodHistory() + modemRestart(122) + listOf(signal(150, -85), signal(160, -86), signal(170, -84)) + loss(190)
        assertThat(run(events).single().reason).isEqualTo("dereg_good_radio")
    }

    @Test
    fun `the descriptor consumes the modem restart and the monitoring gap`() {
        assertThat(analyzer.descriptor.consumes).containsAtLeast("ModemCrash", "MonitoringGap")
    }

    @Test
    fun `a SIM change in the last minute makes nothing`() {
        val sim = at(100).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_REMOVED))
        assertThat(run(goodHistory() + sim + loss())).isEmpty()
    }

    @Test
    fun `a NightJar action in the last minute makes nothing`() {
        val action = at(110, sim = DEVICE, source = Source.SOURCE_APP).copy(
            enforcement_event = EnforcementEvent(feature_id = "radio_kill_switch", action_id = "radio_kill_switch", txn_id = 7, phase = EnforcementEvent.Phase.PHASE_APPLIED),
        )
        assertThat(run(goodHistory() + action + loss())).isEmpty()
    }

    @Test
    fun `an own network type change in the last minute makes nothing, another change does not hide it`() {
        val own = at(115, source = Source.SOURCE_APP).copy(
            net_type_changed = NetTypeChanged(from_net_type = NetType.NET_TYPE_NR_SA, to_net_type = NetType.NET_TYPE_LTE, reason = NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION),
        )
        assertThat(run(goodHistory() + own + loss())).isEmpty()
        state = analyzer.initialState()
        val network = at(115).copy(
            net_type_changed = NetTypeChanged(from_net_type = NetType.NET_TYPE_NR_SA, to_net_type = NetType.NET_TYPE_LTE, reason = NetTypeChanged.Reason.REASON_UNSPECIFIED),
        )
        assertThat(run(goodHistory() + network + loss())).hasSize(1)
    }

    @Test
    fun `a weak or absent signal gives no history`() {
        assertThat(run(listOf(signal(100, -105), signal(110, -101), loss()))).isEmpty()
        state = analyzer.initialState()
        assertThat(run(listOf(signal(100, Int.MIN_VALUE), signal(110, 0), loss()))).isEmpty()
    }

    @Test
    fun `the median decides, so one weak reading among strong ones keeps the history`() {
        assertThat(run(goodHistory() + signal(122, -110) + loss())).hasSize(1)
        state = analyzer.initialState()
        assertThat(run(listOf(signal(100, -85), signal(110, -110), signal(120, -112), loss()))).isEmpty()
        // Two readings: the median is their mean, -100 exactly, which is good.
        state = analyzer.initialState()
        assertThat(run(listOf(signal(100, -90), signal(110, -110), loss()))).hasSize(1)
    }

    @Test
    fun `neighbour cells and low confidence readings do not count as signal history`() {
        assertThat(run(listOf(signal(100, -70, serving = false), signal(110, -72, serving = false), loss()))).isEmpty()
        state = analyzer.initialState()
        assertThat(run(listOf(signal(100, -70, confidence = Confidence.CONFIDENCE_LOW), loss()))).isEmpty()
    }

    @Test
    fun `a strong reading more than a minute old is no longer history`() {
        assertThat(run(listOf(signal(100, -85), loss(s = 161)))).isEmpty()
        state = analyzer.initialState()
        assertThat(run(listOf(signal(100, -85), loss(s = 160)))).hasSize(1)
    }

    @Test
    fun `a loss with no SIM present makes nothing`() {
        assertThat(run(goodHistory() + registration(125, State.STATE_NO_SERVICE, simPresent = false))).isEmpty()
    }

    @Test
    fun `no finding in the first minute, when a suppressing event could be missing`() {
        // No start event: the analyzer first sees an event at 100 s.
        assertThat(feed(goodHistory() + loss())).isEmpty()
        state = analyzer.initialState()
        assertThat(feed(listOf(signal(60, -85)) + listOf(signal(110, -85), loss(s = 120), signal(140, -70, serving = false)))).hasSize(1)
    }

    @Test
    fun `a time jump backwards starts the history again`() {
        feed(listOf(start()) + goodHistory())
        assertThat(feed(listOf(loss(s = 50)))).isEmpty()
        assertThat(GoodRadioDeregistrationState.decode(state).startNs).isEqualTo(50L * NS)
    }

    @Test
    fun `a low confidence loss makes nothing`() {
        assertThat(run(goodHistory() + registration(125, State.STATE_NO_SERVICE, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
    }

    @Test
    fun `one finding per strong history, then a new history is needed`() {
        // The first loss lasts 20 s, so the return at 145 s gives its finding. The loss at 150 s has
        // no new history. The loss at 215 s is judged by the last event, 20 s later.
        val events = goodHistory() + loss() + registration(145, State.STATE_REGISTERED_HOME) + loss(s = 150) +
            listOf(signal(200, -80), signal(210, -82)) + loss(s = 215)
        assertThat(run(events).map { it.tsElapsedNs }).containsExactly(145L * NS, (215L + JUDGE_AFTER_S) * NS).inOrder()
    }

    // ----- Minimum duration of the loss, by event time.

    private fun atNs(ns: Long, event: NormalizedEvent) = event.copy(ts_elapsed_ns = ns)

    @Test
    fun `a sub-second loss during a move from 5G to LTE makes nothing`() {
        val back = atNs(125L * NS + 400_000_000L, registration(125, State.STATE_REGISTERED_HOME))
        val events = listOf(start()) + goodHistory() + loss() + back + signal(150, -84) + signal(170, -83)
        assertThat(feed(events)).isEmpty()
        assertThat(GoodRadioDeregistrationState.decode(state).pending).isNull()
    }

    @Test
    fun `a loss that is still there 15 s later makes the finding at that event`() {
        val loss = loss()
        val stillOut = registration(140, State.STATE_NO_SERVICE)
        val findings = feed(listOf(start()) + goodHistory() + loss + stillOut)
        assertThat(findings.single().tsElapsedNs).isEqualTo(140L * NS)
        assertThat(findings.single().evidenceSeqs).contains(loss.seq)
        assertThat(findings.single().evidenceSeqs).doesNotContain(stillOut.seq)
    }

    @Test
    fun `an event 14 s after the loss does not decide, the next one does`() {
        val early = feed(listOf(start()) + goodHistory() + loss() + signal(139, -70, serving = false))
        assertThat(early).isEmpty()
        assertThat(GoodRadioDeregistrationState.decode(state).pending).isNotNull()
        assertThat(feed(listOf(signal(141, -70, serving = false)))).hasSize(1)
    }

    @Test
    fun `a return to service after more than 15 s still reports the loss`() {
        assertThat(feed(listOf(start()) + goodHistory() + loss() + registration(160, State.STATE_REGISTERED_HOME))).hasSize(1)
    }

    @Test
    fun `a denial or a suppressing event before 15 s ends the loss with no finding`() {
        val enders = listOf(
            registration(130, State.STATE_DENIED),
            airplane(130, on = true),
            reject(130, cause = 15),
            at(130).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_REMOVED)),
            modemRestart(130),
            gap(130),
        )
        for (ender in enders) {
            state = analyzer.initialState()
            val events = listOf(start()) + goodHistory() + loss() + ender + signal(160, -70, serving = false)
            assertWithMessage(ender.toString()).that(feed(events)).isEmpty()
        }
    }

    @Test
    fun `a network detach after the loss does not end it and gives its cause`() {
        val detach = reject(128, cause = 10, procedure = RejectReceived.Procedure.PROCEDURE_DETACH_NW)
        val finding = run(goodHistory() + loss() + detach).single()
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Count(10))
        assertThat(finding.tags).contains("good_radio_deregistration.network_detach")
    }

    @Test
    fun `a second loss state during the wait keeps the first loss and gives one finding`() {
        val first = loss()
        val findings = run(goodHistory() + first + loss(s = 128, state = State.STATE_LIMITED_SERVICE))
        assertThat(findings.single().evidenceSeqs).contains(first.seq)
    }

    @Test
    fun `the pending loss survives a state round trip and a time jump drops it`() {
        feed(listOf(start()) + goodHistory() + loss())
        val decoded = GoodRadioDeregistrationState.decode(state)
        assertThat(decoded.pending).isNotNull()
        assertThat(GoodRadioDeregistrationState.decode(decoded.encode())).isEqualTo(decoded)
        assertThat(feed(listOf(signal(10, -70, serving = false)))).isEmpty()
        assertThat(GoodRadioDeregistrationState.decode(state).pending).isNull()
    }

    @Test
    fun `the state stays bounded, survives a round trip and bad bytes give the empty state`() {
        feed(listOf(start()) + (1L..50L).map { signal(100L + it, -80) })
        val decoded = GoodRadioDeregistrationState.decode(state)
        assertThat(decoded.readings.size).isAtMost(GoodRadioDeregistrationState.MAX_READINGS)
        assertThat(decoded.lastCell).isEqualTo(CELL)
        assertThat(GoodRadioDeregistrationState.decode(decoded.encode())).isEqualTo(decoded)
        assertThat(GoodRadioDeregistrationState.decode(ByteArray(0))).isEqualTo(GoodRadioDeregistrationState())
        assertThat(GoodRadioDeregistrationState.decode(state + byteArrayOf(0))).isEqualTo(GoodRadioDeregistrationState())
    }

    @Test
    fun `other events and ticks leave the state unchanged`() {
        val before = state
        val other = at(1).copy(sim_changed = null)
        assertThat(analyzer.onEvent(other, sim2Context, before, NS).state).isSameInstanceAs(before)
        assertThat(analyzer.onTick(sim2Context, before, NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `the descriptor copy matches the asset and keeps its gates`() {
        assertThat(analyzer.descriptor).isEqualTo(BundledAnalyzers.descriptor(STEM))
        assertThat(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text(STEM))).isEqualTo(analyzer.descriptor)
        assertThat(analyzer.descriptor.gates).containsExactly(GateId.ATTACH_WINDOW, GateId.COVERAGE_HOLE, GateId.SECOND_SIM_WITNESS)
    }

    @Test
    fun `a missing required source blocks the analyzer and each tier state has its text`() {
        val descriptor = analyzer.descriptor
        val compiled = BundledAnalyzers.compile(STEM, mapOf(GoodRadioDeregistrationAnalyzer.ID to analyzer))
        val required = descriptor.requires.all
        assertThat(required).isNotEmpty()
        fun inputs(missing: Set<CapabilityId>) = ActivationInputs(
            capabilities = required.associateWith { if (it in missing) withStatus(AvailabilityStatus.UNAVAILABLE) else available() },
            reachableConfidence = descriptor.consumes.associateWith { Confidence.CONFIDENCE_HIGH },
            providedEventTypes = required.associateWith { descriptor.consumes.toSet() },
        )
        assertThat(ActivationPlanner.evaluate(listOf(compiled), inputs(emptySet())).activeIds).containsExactly(descriptor.id)
        for (missing in required) {
            val report = ActivationPlanner.evaluate(listOf(compiled), inputs(setOf(missing)))
            assertWithMessage(missing.value).that(report.activeIds).isEmpty()
            assertThat(report.of(descriptor.id)?.blockers?.map { it.reason to it.subject })
                .contains(BlockReason.CAPABILITY_UNAVAILABLE to missing.value)
        }

        assertThat(descriptor.tiers).containsExactly(Tier.T1, Tier.T2, Tier.T3, Tier.T4, Tier.T5)
        val strings = BundledAnalyzers.stringNames(DETECTOR)
        for (entry in descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertWithMessage(name).that(strings).contains(name)
        }
        // T4 and T5 run without the detach cause and show this text.
        assertThat(descriptor.unavailable.map { it.reason.value }).contains("@string/good_radio_deregistration_na_tier")
    }

    @Test
    fun `has no deadline for the initial state or a bad state`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private companion object {
        const val STEM = "good-radio-deregistration"
        const val DETECTOR = "good_radio_deregistration"
        const val SIM_2 = 1
        const val DEVICE = -1
        const val NS = 1_000_000_000L

        /** Seconds from the last event to the judging event: more than the 15 s minimum loss. */
        const val JUDGE_AFTER_S = 20L
        const val BASE_WALL_MS = 1_700_000_000_000L
        val CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
    }
}
