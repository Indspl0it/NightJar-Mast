package dev.nightjar.mast.detection.analyzers.jamming.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.jamming.JammingAnalyzer
import dev.nightjar.mast.detection.analyzers.jamming.JammingDescriptor
import dev.nightjar.mast.detection.analyzers.jamming.JammingState
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import org.junit.Test
import java.util.Optional

class JammingAnalyzerTest {
    private val ctx = replaySimContext()
    private var seq = 0L

    private val lteCell = CellKey(
        net_type = NetType.NET_TYPE_LTE,
        mcc = "001",
        mnc = "01",
        tac_or_lac = 0x0101,
        cell_id = 0x10101L,
        pci = 101,
        arfcn = 1_850,
    )
    private val nrCell = CellKey(
        net_type = NetType.NET_TYPE_NR_SA,
        mcc = "001",
        mnc = "01",
        tac_or_lac = 0x0101,
        cell_id = 0x1234501L,
        pci = 201,
        arfcn = 627_264,
    )

    private fun analyzer(strong: ((CellKey?, String) -> Boolean)? = null) = JammingAnalyzer(strong)

    private fun base(
        atS: Long,
        sim: Int = 0,
        source: Source = Source.SOURCE_FW,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atS * SECOND,
        sim = sim,
        source = source,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = 1_795_200_000_000L + atS * 1000,
    )

    private fun sample(atS: Long, rsrp: Int, sinr: Int = 15, cell: CellKey = lteCell, sim: Int = 0) =
        base(atS, sim = sim).copy(
            cell_observed = CellObserved(cell = cell, serving = true, registered = true, rsrp = rsrp, sinr = sinr),
        )

    private fun samples(fromS: Long, toS: Long, rsrp: Int, everyS: Long = 5, sinr: Int = 15, cell: CellKey = lteCell) =
        (fromS..toS step everyS).map { sample(it, rsrp, sinr, cell) }

    private fun reg(atS: Long, state: RegistrationState.State, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        base(atS, confidence = confidence)
            .copy(registration_state = RegistrationState(state = state, net_type = NetType.NET_TYPE_LTE, sim_present = true))

    private fun simChanged(atS: Long, change: SimChanged.Change = SimChanged.Change.CHANGE_ICCID_CHANGED, sim: Int = 0) =
        base(atS, sim = sim).copy(sim_changed = SimChanged(change = change, user_initiated = true))

    private fun gap(atS: Long) = base(atS, sim = -1).copy(
        monitoring_gap = MonitoringGap(
            start_elapsed_ns = (atS - 30) * SECOND,
            end_elapsed_ns = atS * SECOND,
            reason = MonitoringGap.Reason.REASON_MODEM_SSR,
        ),
    )

    private fun lost(atS: Long) = reg(atS, RegistrationState.State.STATE_NO_SERVICE)

    private fun rlf(atS: Long) = base(atS, source = Source.SOURCE_F3, confidence = Confidence.CONFIDENCE_MEDIUM)
        .copy(
            rrc_event_observed = RrcEventObserved(
                kind = RrcEventObserved.Kind.KIND_RLF,
                net_type = NetType.NET_TYPE_LTE,
            ),
        )

    private fun airplane(atS: Long, on: Boolean) = base(atS, sim = -1)
        .copy(
            radio_power_changed = RadioPowerChanged(
                airplane_mode = on,
                radio_on = !on,
                cause = RadioPowerChanged.Cause.CAUSE_USER,
            ),
        )

    private fun journal(atS: Long, phase: EnforcementEvent.Phase, txn: Long = 1L) =
        base(atS).copy(
            enforcement_event = EnforcementEvent(
                feature_id = "network_type",
                action_id = "set_network_type",
                txn_id = txn,
                phase = phase,
            ),
        )

    private class Run(val findings: List<Finding>, val state: ByteArray)

    /** Runs [events] in time order with a tick before each event, as the lane does, and a last tick at [endS]. */
    private fun run(
        events: List<NormalizedEvent>,
        endS: Long? = null,
        context: SimContext = ctx,
        subject: JammingAnalyzer = analyzer(),
        start: ByteArray = subject.initialState(),
    ): Run {
        var state = start
        val findings = ArrayList<Finding>()
        for (event in events.sortedBy { it.ts_elapsed_ns }) {
            val tick = subject.onTick(context, state, event.ts_elapsed_ns)
            state = tick.state
            findings += tick.findings
            val step = subject.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        if (endS != null) {
            val tick = subject.onTick(context, state, endS * SECOND)
            state = tick.state
            findings += tick.findings
        }
        return Run(findings, state)
    }

    private fun List<Finding>.reasons(): List<String> = map { it.reason }

    @Test
    fun `the next deadline is the end of the loss time and the tick reports from then on`() {
        val subject = analyzer()
        assertThat(subject.nextDeadlineNs(subject.initialState(), 0L)).isNull()
        assertThat(subject.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        val open = run(samples(T, T + 60, -82) + lost(T + 61)).state
        val deadline = subject.nextDeadlineNs(open, 0L)
        assertThat(deadline).isEqualTo((T + 61) * SECOND + JammingAnalyzer.LOSS_NS)
        assertThat(subject.onTick(ctx, open, deadline!! - 1).findings).isEmpty()
        assertThat(subject.onTick(ctx, open, deadline).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_NO_SERVICE)
    }

    @Test
    fun `the reach finding sets a deadline on the lower lane while the other SIM is out of service`() {
        val suspect = clusterKeyOf(lteCell)
        val strong = analyzer { _, cluster -> cluster == suspect }
        val both = ctx.copy(
            otherSim = SimContextSummary(
                SimSlot(1), null, null, null, null, RegistrationState.State.STATE_NO_SERVICE, roaming = false,
            ),
        )
        // A poor signal history: no "no service" finding, only the reach finding can come.
        val open = run(samples(T, T + 60, -116) + lost(T + 61), context = both, subject = strong).state
        val deadline = strong.nextDeadlineNs(both, open, 0L)
        assertThat(deadline).isEqualTo((T + 61) * SECOND + JammingAnalyzer.LOSS_NS)
        assertThat(strong.nextDeadlineNs(open, 0L)).isNull()
        assertThat(strong.onTick(both, open, deadline!!).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_REACH)

        // The other SIM still has service: the tick would do nothing, so there is no deadline.
        val otherOk = both.copy(
            otherSim = both.otherSim!!.copy(registrationState = RegistrationState.State.STATE_EMERGENCY_ONLY),
        )
        assertThat(strong.nextDeadlineNs(otherOk, open, 0L)).isNull()
    }

    @Test
    fun `a good RSRP median for 60 seconds and 20 seconds without service gives no_service_good_signal`() {
        val loss = lost(T + 61)
        val events = samples(T, T + 60, -82) + loss
        assertThat(run(events, endS = T + 75).findings).isEmpty()
        val found = run(events, endS = T + 81).findings
        assertThat(found.reasons()).containsExactly(JammingAnalyzer.REASON_NO_SERVICE)
        val finding = found.single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SERVICE_DROPPED)
        assertThat(finding.tsElapsedNs).isEqualTo((T + 61) * SECOND)
        assertThat(finding.evidenceSeqs).contains(loss.seq)
        assertThat(finding.tags).contains(JammingAnalyzer.TAG_RSRP_MEDIAN + -82)
        assertThat(finding.clusterKey).isEqualTo(clusterKeyOf(lteCell))
        // Once a loss.
        assertThat(run(events, endS = T + 600).findings).hasSize(1)
    }

    @Test
    fun `the good threshold is -100 dBm on LTE and -105 dBm on NR, and a mixed history uses LTE`() {
        assertThat(run(samples(T, T + 60, -100) + lost(T + 61), endS = T + 80).findings).hasSize(1)
        assertThat(run(samples(T, T + 60, -101) + lost(T + 61), endS = T + 80).findings).isEmpty()
        assertThat(run(samples(T, T + 60, -104, cell = nrCell) + lost(T + 61), endS = T + 80).findings).hasSize(1)
        assertThat(run(samples(T, T + 60, -106, cell = nrCell) + lost(T + 61), endS = T + 80).findings).isEmpty()
        val mixed = samples(T, T + 30, -103, cell = nrCell) + samples(T + 32, T + 60, -103)
        assertThat(run(mixed + lost(T + 61), endS = T + 80).findings).isEmpty()
    }

    @Test
    fun `searching counts as a loss, emergency-only does not, and a short loss or unknown state gives nothing`() {
        val history = samples(T, T + 60, -85)
        assertThat(run(history + reg(T + 61, RegistrationState.State.STATE_SEARCHING), endS = T + 80).findings)
            .hasSize(1)
        assertThat(run(history + reg(T + 61, RegistrationState.State.STATE_EMERGENCY_ONLY), endS = T + 200).findings)
            .isEmpty()
        // A fall from emergency-only to no service is a loss.
        val fall = history + reg(T + 55, RegistrationState.State.STATE_EMERGENCY_ONLY) + lost(T + 61)
        assertThat(run(fall, endS = T + 80).findings).hasSize(1)
        // Service back after 10 seconds.
        assertThat(
            run(history + lost(T + 61) + reg(T + 71, RegistrationState.State.STATE_REGISTERED_HOME), endS = T + 200)
                .findings,
        ).isEmpty()
        // An unknown state, or a report below MEDIUM, ends the loss.
        assertThat(
            run(history + lost(T + 61) + reg(T + 65, RegistrationState.State.STATE_UNSPECIFIED), endS = T + 200)
                .findings,
        ).isEmpty()
        assertThat(
            run(
                history + lost(T + 61) + reg(
                    T + 65,
                    RegistrationState.State.STATE_NO_SERVICE,
                    Confidence.CONFIDENCE_LOW,
                ),
                endS = T + 200,
            ).findings,
        ).isEmpty()
        assertThat(
            run(
                history + reg(T + 61, RegistrationState.State.STATE_NO_SERVICE, Confidence.CONFIDENCE_LOW),
                endS = T + 200,
            ).findings,
        ).isEmpty()
    }

    @Test
    fun `a poor, short or missing signal history is not a good history`() {
        // Both SIMs in a coverage hole: the history is poor, so this analyzer reports nothing.
        assertThat(run(samples(T, T + 60, -116) + lost(T + 61), endS = T + 200).findings).isEmpty()
        assertThat(run(listOf(sample(T + 55, -80), sample(T + 58, -80), lost(T + 61)), endS = T + 200).findings)
            .isEmpty()
        assertThat(run(listOf(lost(T + 61)), endS = T + 200).findings).isEmpty()
        // Samples older than 60 seconds do not count.
        assertThat(run(samples(T, T + 30, -80) + lost(T + 100), endS = T + 200).findings).isEmpty()
        // Absent values and samples of the other SIM do not count.
        val absent = (T..T + 60 step 5).map { sample(it, Int.MIN_VALUE) }
        assertThat(run(absent + lost(T + 61), endS = T + 200).findings).isEmpty()
        val otherSim = (T..T + 60 step 5).map { sample(it, -80, sim = 1) }
        assertThat(run(otherSim + lost(T + 61), endS = T + 200).findings).isEmpty()
    }

    @Test
    fun `RSRP -80 dBm with SINR -3 dB for 12 seconds gives sinr_collapse_high_rsrp once`() {
        val found = run(samples(T, T + 12, -80, everyS = 1, sinr = -3)).findings
        assertThat(found.reasons()).containsExactly(JammingAnalyzer.REASON_SINR)
        val finding = found.single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Count(10))
        assertThat(finding.tsElapsedNs).isEqualTo((T + 10) * SECOND)
        assertThat(run(samples(T, T + 9, -80, everyS = 1, sinr = -3)).findings).isEmpty()
        // A weak RSRP, a positive SINR, absent SINR or a long gap between samples is not the signature.
        assertThat(run(samples(T, T + 20, -96, everyS = 1, sinr = -3)).findings).isEmpty()
        assertThat(run(samples(T, T + 20, -80, everyS = 1, sinr = 1)).findings).isEmpty()
        assertThat(run(samples(T, T + 20, -80, everyS = 1, sinr = Int.MIN_VALUE)).findings).isEmpty()
        assertThat(run(samples(T, T + 40, -80, everyS = 6, sinr = -3)).findings).isEmpty()
        // A good sample ends the period; a new period can report again.
        val twice = samples(T, T + 12, -80, everyS = 1, sinr = -3) + sample(T + 13, -80) + samples(
            T + 14,
            T + 26,
            -80,
            everyS = 1,
            sinr = -3,
        )
        assertThat(run(twice).findings).hasSize(2)
    }

    @Test
    fun `three radio link failures in five minutes with a good history give one rlf_burst`() {
        val history = samples(T, T + 400, -85)
        val found = run(history + rlf(T + 100) + rlf(T + 150) + rlf(T + 200) + rlf(T + 250)).findings
        assertThat(found.reasons()).containsExactly(JammingAnalyzer.REASON_RLF_BURST)
        assertThat(found.single().tags).contains(JammingAnalyzer.TAG_RLF_COUNT + 3)
        assertThat(found.single().tsElapsedNs).isEqualTo((T + 200) * SECOND)
        // Spread over more than five minutes, or with a poor history: nothing.
        assertThat(run(history + rlf(T + 10) + rlf(T + 200) + rlf(T + 320)).findings).isEmpty()
        assertThat(run(samples(T, T + 400, -112) + rlf(T + 100) + rlf(T + 150) + rlf(T + 200)).findings).isEmpty()
    }

    @Test
    fun `airplane mode and the two minutes after a radio change give nothing`() {
        val history = samples(T, T + 200, -82)
        assertThat(
            run(history + airplane(T + 60, true) + lost(T + 61) + airplane(T + 150, false), endS = T + 400).findings,
        ).isEmpty()
        // A radio change during the loss blocks it.
        assertThat(run(history + lost(T + 61) + airplane(T + 70, true), endS = T + 400).findings).isEmpty()
        // A loss 61 seconds after a radio change is blocked; one 131 seconds after it is not.
        val settled = listOf(airplane(T - 1, false)) + history
        assertThat(run(settled + lost(T + 61), endS = T + 400).findings).isEmpty()
        assertThat(
            run(settled.filter { it.ts_elapsed_ns <= (T + 130) * SECOND } + lost(T + 131), endS = T + 400).findings,
        ).hasSize(1)
        // The SINR signature is not reported while the radio is off.
        assertThat(run(listOf(airplane(T - 1, true)) + samples(T, T + 20, -80, everyS = 1, sinr = -3)).findings)
            .isEmpty()
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(JammingAnalyzer.ID))
        assertThat(all.map { it.name }).containsAtLeast(
            "no_service_good_signal",
            "rlf_burst_good_signal",
            "sinr_collapse_high_rsrp",
            "normal_day_short_dropout",
            "travel_roaming_coverage_hole",
            "dense_city_handover_storm_new_tower",
            "airplane_mode_cycle",
            "modem_restart_gap",
            "sim_removed_by_user",
            "low_confidence_radio_loss",
            "other_sim_no_service",
            "emergency_only_service",
            "missing_signal_values",
        )
        for (fixture in all) {
            val lane = laneFor(analyzer(), fixture)
            val found = lane.feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
            for (expected in fixture.expected) {
                assertThat(expected.analyzer).isEqualTo(JammingAnalyzer.ID)
                assertThat(expected.version).isEqualTo(JammingAnalyzer.VERSION)
            }
        }
    }

    @Test
    fun `a SIM change, a monitoring gap and a missing SIM give no loss of service finding`() {
        val history = samples(T, T + 200, -82)
        // The control: the same loss with nothing before it is reported.
        assertThat(run(history + lost(T + 201), endS = T + 230).findings).hasSize(1)
        // A SIM change or a gap during the loss blocks it.
        assertThat(run(history + lost(T + 201) + simChanged(T + 205), endS = T + 400).findings).isEmpty()
        assertThat(run(history + lost(T + 201) + gap(T + 215), endS = T + 400).findings).isEmpty()
        // A loss in the two minutes after a SIM change or a gap is blocked; the SIM change of the other SIM is not.
        assertThat(run(history + simChanged(T + 190) + lost(T + 201), endS = T + 400).findings).isEmpty()
        assertThat(run(history + gap(T + 190) + lost(T + 201), endS = T + 400).findings).isEmpty()
        assertThat(run(history + simChanged(T + 190, sim = 1) + lost(T + 201), endS = T + 400).findings).hasSize(1)
        // A registration record that says no SIM is present is not a loss of service.
        val noSim = base(T + 201).copy(
            registration_state = RegistrationState(
                state = RegistrationState.State.STATE_NO_SERVICE,
                net_type = NetType.NET_TYPE_LTE,
                sim_present = false,
            ),
        )
        assertThat(run(history + noSim, endS = T + 400).findings).isEmpty()
        // The burst and the SINR counters start over after a gap.
        val burst = listOf(rlf(T + 150), rlf(T + 160), gap(T + 170), rlf(T + 180))
        assertThat(run(history + burst, endS = T + 400).findings).isEmpty()
        assertThat(run(history + listOf(rlf(T + 150), rlf(T + 160), rlf(T + 180)), endS = T + 400).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_RLF_BURST)
    }

    @Test
    fun `a NightJar action in the journal blocks the loss, a drift report does not`() {
        val history = samples(T, T + 300, -82)
        assertThat(
            run(history + journal(T + 40, EnforcementEvent.Phase.PHASE_COMMITTED) + lost(T + 61), endS = T + 400)
                .findings,
        ).isEmpty()
        // An open transaction with no end yet.
        assertThat(
            run(history + journal(T + 10, EnforcementEvent.Phase.PHASE_BEGIN) + lost(T + 200), endS = T + 290).findings,
        ).isEmpty()
        assertThat(
            run(history + journal(T + 40, EnforcementEvent.Phase.PHASE_DRIFT) + lost(T + 61), endS = T + 400).findings,
        ).hasSize(1)
    }

    @Test
    fun `every SIM out of service on a cell with an open STRONG incident gives all_sims_lost_service_suspect_cell`() {
        val suspect = clusterKeyOf(lteCell)
        val strong = analyzer { _, cluster -> cluster == suspect }
        val both = ctx.copy(
            otherSim = SimContextSummary(
                SimSlot(1),
                null,
                null,
                null,
                null,
                RegistrationState.State.STATE_NO_SERVICE,
                roaming = false,
            ),
        )
        val events = samples(T, T + 60, -82) + lost(T + 61)
        val found = run(events, endS = T + 80, context = both, subject = strong).findings
        assertThat(found.reasons())
            .containsExactly(JammingAnalyzer.REASON_NO_SERVICE, JammingAnalyzer.REASON_REACH)
            .inOrder()
        val reach = found.last()
        assertThat(reach.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(reach.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(found.map { it.clusterKey }.toSet()).containsExactly(suspect)
        // It does not need a good history.
        val poor = run(samples(T, T + 60, -116) + lost(T + 61), endS = T + 80, context = both, subject = strong)
            .findings
        assertThat(poor.reasons()).containsExactly(JammingAnalyzer.REASON_REACH)
        // The other SIM still has service, no STRONG incident, no incident feed, or the higher SIM slot.
        val otherOk = both.copy(
            otherSim = both.otherSim!!.copy(registrationState = RegistrationState.State.STATE_EMERGENCY_ONLY),
        )
        assertThat(run(events, endS = T + 80, context = otherOk, subject = strong).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(run(events, endS = T + 80, context = both, subject = analyzer { _, _ -> false }).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(run(events, endS = T + 80, context = both, subject = analyzer(null)).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(
            run(
                events,
                endS = T + 80,
                context = both,
                subject = analyzer { _, _ -> throw IllegalStateException("feed") },
            ).findings.reasons(),
        )
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        val higher = ctx.copy(
            sim = SimSlot(1),
            otherSim = SimContextSummary(
                SimSlot(0),
                null,
                null,
                null,
                null,
                RegistrationState.State.STATE_NO_SERVICE,
                roaming = false,
            ),
        )
        val higherEvents = (T..T + 60 step 5)
            .map { sample(it, -82, sim = 1) } + base(T + 61, sim = 1)
            .copy(registration_state = RegistrationState(state = RegistrationState.State.STATE_NO_SERVICE, sim_present = true))
        assertThat(run(higherEvents, endS = T + 80, context = higher, subject = strong).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_NO_SERVICE)
        // The feed adapter needs an open incident on the cluster.
        assertThat(JammingAnalyzer.strongOpenOn(emptyList(), lteCell, suspect!!)).isFalse()
        assertThat(JammingAnalyzer.strongOpenOn(emptyList(), null, Finding.NO_CLUSTER)).isFalse()
        assertThat(JammingAnalyzer(Optional.empty()).meta.id).isEqualTo(JammingAnalyzer.ID)
    }

    @Test
    fun `a clock that goes back starts over and the state round-trips`() {
        val subject = analyzer()
        val open = run(samples(T, T + 60, -82) + lost(T + 61), subject = subject).state
        assertThat(JammingState.decode(open).loss).isNotNull()
        val after = JammingState.decode(run(listOf(sample(10, -82)), start = open, subject = subject).state)
        assertThat(after.loss).isNull()
        assertThat(after.samples).hasSize(1)
        assertThat(JammingState.decode(open).encode()).isEqualTo(open)
        for (bytes in listOf(ByteArray(0), byteArrayOf(7), open.copyOf(open.size - 1), open + 0)) {
            assertThat(JammingState.decode(bytes)).isEqualTo(JammingState())
            subject.onEvent(lost(T), ctx, bytes, T * SECOND)
            subject.onTick(ctx, bytes, T * SECOND)
        }
        assertThat(subject.onEvent(lost(-1), ctx, open, 0).state).isEqualTo(open)
        assertThat(subject.onTick(ctx, subject.initialState(), SECOND).state).isEqualTo(subject.initialState())
        // The sample list stays bounded.
        val dense = (0 until 300).map { k -> sample(T, -82).copy(ts_elapsed_ns = T * SECOND + k * 100_000_000L) }
        val many = JammingState.decode(run(dense, subject = subject).state)
        assertThat(many.samples).hasSize(240)
        assertThat(many.droppedSamples).isEqualTo(60L)
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(AnalyzerDescriptorYaml.decode(JammingDescriptor.YAML)).isEqualTo(asset)
        assertThat(analyzer().meta.requires).isEqualTo(asset.requires.all.toSet())
        assertThat(asset.signals.map { it.key }).containsExactlyElementsIn(JammingAnalyzer.REASONS)
    }

    @Test
    fun `a missing required capability blocks the analyzer and every reason names a string`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        val compiled = BundledAnalyzers.compile(STEM, mapOf(JammingAnalyzer.ID to analyzer()))
        assertThat(ActivationPlanner.evaluate(listOf(compiled), activationInputs(asset)).activeIds)
            .containsExactly(JammingAnalyzer.ID)
        val strings = BundledAnalyzers.stringNames(JammingAnalyzer.ID)
        assertThat(asset.unavailable).isNotEmpty()
        for (reason in asset.unavailable) {
            assertWithMessage(reason.resourceName).that(strings).contains(reason.resourceName)
            for (id in asset.requires.all) {
                val blockers = ActivationPlanner.evaluate(
                    listOf(compiled),
                    activationInputs(asset, mapOf(id.value to reason.state.status)),
                )
                    .of(JammingAnalyzer.ID)?.blockers.orEmpty()
                if (reason.state.status == AvailabilityStatus.DEGRADED) {
                    assertWithMessage("${id.value} degraded").that(blockers).isEmpty()
                } else {
                    assertWithMessage("${id.value} ${reason.state.status}")
                        .that(blockers)
                        .contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id.value))
                }
            }
        }
    }

    private companion object {
        const val STEM = "jamming"
        const val SECOND = 1_000_000_000L
        const val T = 10_000L
    }
}
