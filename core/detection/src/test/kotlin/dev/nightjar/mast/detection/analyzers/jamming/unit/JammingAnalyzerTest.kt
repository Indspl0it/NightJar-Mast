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

    private val suspect = clusterKeyOf(lteCell)

    /** An analyzer whose incident feed says the last serving cell has an open STRONG incident. */
    private fun strongFeed() = analyzer { _, cluster -> cluster == suspect }

    /** A lane context where the other SIM (slot 1) is out of service too. */
    private val both = ctx.copy(
        otherSim = SimContextSummary(
            SimSlot(1), null, null, null, null, RegistrationState.State.STATE_NO_SERVICE, roaming = false,
        ),
    )

    /** Runs [events] on the lane of SIM 1 with both SIMs out of service and a STRONG incident on the cell. */
    private fun reachRun(events: List<NormalizedEvent>, endS: Long? = null) =
        run(events, endS = endS, context = both, subject = strongFeed())

    @Test
    fun `a loss of service alone sets no deadline and the tick reports nothing`() {
        val subject = analyzer()
        assertThat(subject.nextDeadlineNs(subject.initialState(), 0L)).isNull()
        assertThat(subject.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        // A single SIM that loses service after a good signal is reported by the deregistration
        // analyzer, not here: no deadline and no finding, however long the loss lasts.
        val open = run(samples(T, T + 60, -82) + lost(T + 61)).state
        assertThat(JammingState.decode(open).loss).isNotNull()
        assertThat(subject.nextDeadlineNs(open, 0L)).isNull()
        assertThat(subject.nextDeadlineNs(ctx, open, 0L)).isNull()
        assertThat(subject.onTick(ctx, open, (T + 61) * SECOND + JammingAnalyzer.REACH_LOSS_NS).findings).isEmpty()
        assertThat(subject.onTick(ctx, open, (T + 6000) * SECOND).findings).isEmpty()
    }

    @Test
    fun `the reach finding sets a deadline on the lower lane while the other SIM is out of service`() {
        val strong = strongFeed()
        // A poor signal history: the reach finding does not need a good history.
        val open = run(samples(T, T + 60, -116) + lost(T + 61), context = both, subject = strong).state
        val deadline = strong.nextDeadlineNs(both, open, 0L)
        assertThat(deadline).isEqualTo((T + 61) * SECOND + JammingAnalyzer.REACH_LOSS_NS)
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
    fun `a single SIM without service after a good signal gives no finding of this analyzer`() {
        val events = samples(T, T + 60, -82) + lost(T + 61)
        assertThat(run(events, endS = T + 81).findings).isEmpty()
        assertThat(run(events, endS = T + 600).findings).isEmpty()
        // The other SIM has service: still nothing.
        val otherOk = ctx.copy(
            otherSim = SimContextSummary(
                SimSlot(1), null, null, null, null, RegistrationState.State.STATE_REGISTERED_HOME, roaming = false,
            ),
        )
        assertThat(run(events, endS = T + 600, context = otherOk, subject = strongFeed()).findings).isEmpty()
        assertThat(JammingAnalyzer.REASONS)
            .containsExactly(
                JammingAnalyzer.REASON_RLF_BURST,
                JammingAnalyzer.REASON_SINR,
                JammingAnalyzer.REASON_REACH,
            )
            .inOrder()
    }

    @Test
    fun `the good history threshold is -100 dBm on LTE and -105 dBm on NR, and a mixed history uses LTE`() {
        fun burst(history: List<NormalizedEvent>) =
            run(history + rlf(T + 100) + rlf(T + 110) + rlf(T + 120)).findings
        assertThat(burst(samples(T + 60, T + 120, -100))).hasSize(1)
        assertThat(burst(samples(T + 60, T + 120, -101))).isEmpty()
        assertThat(burst(samples(T + 60, T + 120, -104, cell = nrCell))).hasSize(1)
        assertThat(burst(samples(T + 60, T + 120, -106, cell = nrCell))).isEmpty()
        val mixed = samples(T + 60, T + 90, -103, cell = nrCell) + samples(T + 92, T + 120, -103)
        assertThat(burst(mixed)).isEmpty()
    }

    @Test
    fun `a poor, short, old or missing signal history gives no burst`() {
        fun burst(history: List<NormalizedEvent>) =
            run(history + rlf(T + 100) + rlf(T + 110) + rlf(T + 120)).findings
        assertThat(burst(samples(T + 60, T + 120, -116))).isEmpty()
        assertThat(burst(listOf(sample(T + 115, -80), sample(T + 118, -80)))).isEmpty()
        assertThat(burst(emptyList())).isEmpty()
        // Samples older than 60 seconds do not count.
        assertThat(burst(samples(T, T + 30, -80))).isEmpty()
        // Absent values and samples of the other SIM do not count.
        assertThat(burst((T + 60..T + 120 step 5).map { sample(it, Int.MIN_VALUE) })).isEmpty()
        assertThat(burst((T + 60..T + 120 step 5).map { sample(it, -80, sim = 1) })).isEmpty()
    }

    @Test
    fun `a 2G or 3G serving cell clears the LTE history so an old good signal does not explain a burst`() {
        val gsm = lteCell.copy(net_type = NetType.NET_TYPE_GSM, cell_id = 1001L, pci = null, arfcn = null)
        val history = samples(T + 60, T + 100, -82)
        val afterGsm = history + sample(T + 105, Int.MIN_VALUE, cell = gsm) + rlf(T + 110) + rlf(T + 115) + rlf(T + 120)
        assertThat(run(afterGsm).findings).isEmpty()
        // The control: the same burst with no 2G cell between is reported.
        assertThat(run(history + rlf(T + 110) + rlf(T + 115) + rlf(T + 120)).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_RLF_BURST)
    }

    @Test
    fun `RSRP -80 dBm with SINR -3 dB for 12 seconds gives sinr_collapse_high_rsrp once`() {
        val found = run(samples(T, T + 12, -80, everyS = 1, sinr = -3)).findings
        assertThat(found.reasons()).containsExactly(JammingAnalyzer.REASON_SINR)
        val finding = found.single()
        // Interference alone is ordinary at a cell edge: it supports other signals and never raises one.
        assertThat(finding.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SERVICE_DROPPED)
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
        // The control: the loss of both SIMs on a suspect cell is reported.
        assertThat(reachRun(history + lost(T + 61), endS = T + 400).findings.reasons())
            .containsExactly(JammingAnalyzer.REASON_REACH)
        assertThat(
            reachRun(history + airplane(T + 60, true) + lost(T + 61) + airplane(T + 150, false), endS = T + 400)
                .findings,
        ).isEmpty()
        // A radio change during the loss blocks it.
        assertThat(reachRun(history + lost(T + 61) + airplane(T + 70, true), endS = T + 400).findings).isEmpty()
        // A loss 61 seconds after a radio change is blocked; one 131 seconds after it is not.
        val settled = listOf(airplane(T - 1, false)) + history
        assertThat(reachRun(settled + lost(T + 61), endS = T + 400).findings).isEmpty()
        assertThat(
            reachRun(settled.filter { it.ts_elapsed_ns <= (T + 130) * SECOND } + lost(T + 131), endS = T + 400)
                .findings,
        ).hasSize(1)
        // The SINR signature is not reported while the radio is off.
        assertThat(run(listOf(airplane(T - 1, true)) + samples(T, T + 20, -80, everyS = 1, sinr = -3)).findings)
            .isEmpty()
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(JammingAnalyzer.ID))
        assertThat(all.map { it.name }).containsAtLeast(
            "single_sim_loss_good_signal",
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
        assertThat(reachRun(history + lost(T + 201), endS = T + 270).findings).hasSize(1)
        // A SIM change or a gap during the loss blocks it.
        assertThat(reachRun(history + lost(T + 201) + simChanged(T + 205), endS = T + 400).findings).isEmpty()
        assertThat(reachRun(history + lost(T + 201) + gap(T + 215), endS = T + 400).findings).isEmpty()
        // A loss in the two minutes after a SIM change or a gap is blocked; the SIM change of the other SIM is not.
        assertThat(reachRun(history + simChanged(T + 190) + lost(T + 201), endS = T + 400).findings).isEmpty()
        assertThat(reachRun(history + gap(T + 190) + lost(T + 201), endS = T + 400).findings).isEmpty()
        assertThat(reachRun(history + simChanged(T + 190, sim = 1) + lost(T + 201), endS = T + 400).findings)
            .hasSize(1)
        // A registration record that says no SIM is present is not a loss of service.
        val noSim = base(T + 201).copy(
            registration_state = RegistrationState(
                state = RegistrationState.State.STATE_NO_SERVICE,
                net_type = NetType.NET_TYPE_LTE,
                sim_present = false,
            ),
        )
        assertThat(reachRun(history + noSim, endS = T + 400).findings).isEmpty()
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
            reachRun(history + journal(T + 40, EnforcementEvent.Phase.PHASE_COMMITTED) + lost(T + 61), endS = T + 400)
                .findings,
        ).isEmpty()
        // An open transaction with no end yet.
        assertThat(
            reachRun(history + journal(T + 10, EnforcementEvent.Phase.PHASE_BEGIN) + lost(T + 200), endS = T + 290)
                .findings,
        ).isEmpty()
        assertThat(
            reachRun(history + journal(T + 40, EnforcementEvent.Phase.PHASE_DRIFT) + lost(T + 61), endS = T + 400)
                .findings,
        ).hasSize(1)
    }

    @Test
    fun `every SIM out of service on a cell with an open STRONG incident gives all_sims_lost_service_suspect_cell`() {
        val strong = strongFeed()
        val events = samples(T, T + 60, -82) + lost(T + 61)
        // 59 s without service is too short; 60 s is the minimum, the same as the deregistration analyzer.
        assertThat(run(events, endS = T + 120, context = both, subject = strong).findings).isEmpty()
        val found = run(events, endS = T + 121, context = both, subject = strong).findings
        assertThat(found.reasons()).containsExactly(JammingAnalyzer.REASON_REACH)
        val reach = found.single()
        assertThat(reach.rawSeverity).isEqualTo(RawSeverity.HIGH)
        // It supports the deregistration finding and never opens an incident alone.
        assertThat(reach.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(found.map { it.clusterKey }.toSet()).containsExactly(suspect)
        // It does not need a good history.
        val poor = run(samples(T, T + 60, -116) + lost(T + 61), endS = T + 130, context = both, subject = strong)
            .findings
        assertThat(poor.reasons()).containsExactly(JammingAnalyzer.REASON_REACH)
        // The other SIM still has service, no STRONG incident, no incident feed, or the higher SIM slot.
        val otherOk = both.copy(
            otherSim = both.otherSim!!.copy(registrationState = RegistrationState.State.STATE_EMERGENCY_ONLY),
        )
        assertThat(run(events, endS = T + 130, context = otherOk, subject = strong).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(run(events, endS = T + 130, context = both, subject = analyzer { _, _ -> false }).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(run(events, endS = T + 130, context = both, subject = analyzer(null)).findings.reasons())
            .doesNotContain(JammingAnalyzer.REASON_REACH)
        assertThat(
            run(
                events,
                endS = T + 130,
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
        assertThat(run(higherEvents, endS = T + 130, context = higher, subject = strong).findings).isEmpty()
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
        // The single-SIM loss reason moved to the deregistration analyzer, and interference alone
        // is corroboration.
        assertThat(asset.signals.map { it.key }).doesNotContain("no_service_good_signal")
        assertThat(asset.signals.single { it.key == JammingAnalyzer.REASON_SINR }.resolvedClass)
            .isEqualTo(SignalClass.CORROBORATION)
        assertThat(asset.signals.single { it.key == JammingAnalyzer.REASON_REACH }.resolvedClass)
            .isEqualTo(SignalClass.CORROBORATION)
        assertThat(JammingAnalyzer.REACH_LOSS_NS).isEqualTo(60_000_000_000L)
        assertThat(asset.version).isEqualTo(JammingAnalyzer.VERSION)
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
