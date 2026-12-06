package dev.nightjar.mast.detection.analyzers.crash_correlator.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.detection.analyzers.common.AnalyzerSupport.clusterKeyOf
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorAnalyzer
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorDescriptor
import dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorState
import dev.nightjar.mast.detection.analyzers.crash_correlator.PastRestart
import dev.nightjar.mast.detection.analyzers.crash_correlator.PendingRestart
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.Blocker
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import java.util.Optional
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.ProcessCrash
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import org.junit.Test

class CrashCorrelatorAnalyzerTest {
    private val analyzer = CrashCorrelatorAnalyzer(PROFILE_NAMES)
    private val ctx = replaySimContext()
    private var seq = 0L

    private val cellA = CellKey(
        net_type = NetType.NET_TYPE_NR_SA,
        mcc = "001",
        mnc = "01",
        tac_or_lac = 0x0101,
        cell_id = 0x1234501L,
        pci = 101,
        arfcn = 627_264,
    )
    private val cellB = cellA.copy(cell_id = 0x1234502L, pci = 102)
    private val cellC = cellA.copy(cell_id = 0x1234503L, pci = 103)

    private fun base(
        atS: Long,
        source: Source = Source.SOURCE_FW,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atS * SECOND,
        sim = 0,
        source = source,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = WALL0 + atS * 1000,
    )

    private fun serving(atS: Long, cell: CellKey = cellA, source: Source = Source.SOURCE_FW) =
        base(atS, source).copy(cell_observed = CellObserved(cell = cell, serving = true, registered = true))

    private fun nas(atS: Long, source: Source = Source.SOURCE_F3) =
        base(atS, source, Confidence.CONFIDENCE_MEDIUM).copy(
            nas_procedure_observed = NasProcedureObserved(
                procedure = NasProcedureObserved.Procedure.PROCEDURE_TAU_ACCEPT,
            ),
        )

    private fun call(atS: Long) = base(atS).copy(call_state_changed = CallStateChanged())

    private fun sim(atS: Long) = base(atS).copy(sim_changed = SimChanged())

    private fun build(atS: Long, version: String = BUILD_1) = base(atS)
        .copy(modem_build_info = ModemBuildInfo(baseband_version = version))

    private fun crash(
        atS: Long,
        marker: Long = 0L,
        to: ModemCrash.ModemState = ModemCrash.ModemState.MODEM_STATE_CRASHED,
        from: ModemCrash.ModemState = ModemCrash.ModemState.MODEM_STATE_RUNNING,
        subsystem: String = "mss",
        devcoredump: Boolean = false,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
        lastCell: CellKey? = null,
    ) = base(atS, Source.SOURCE_SYSFS, confidence).copy(
        modem_crash = ModemCrash(
            subsystem = subsystem,
            from_state = from,
            to_state = to,
            devcoredump = devcoredump,
            crash_marker_seq = marker,
            last_cell = lastCell,
        ),
    )

    private fun journal(
        atS: Long,
        phase: EnforcementEvent.Phase,
        action: String = "apply_now_restart",
        txn: Long = 7L,
        feature: String = "radio",
    ) =
        base(atS).copy(
            enforcement_event = EnforcementEvent(feature_id = feature, action_id = action, txn_id = txn, phase = phase),
        )

    private fun appCrash(
        atS: Long,
        process: ProcessCrash.Process = ProcessCrash.Process.PROCESS_PHONE,
        pkg: String = "com.android.phone",
    ) =
        base(atS).copy(
            process_crash = ProcessCrash(
                process = process,
                package_ = pkg,
                kind = ProcessCrash.Kind.KIND_JAVA_EXCEPTION,
            ),
        )

    /** A restart on [cell] at [atS] that the modem build after it confirms as no update. */
    private fun restart(atS: Long, marker: Long, cell: CellKey? = cellA): List<NormalizedEvent> =
        listOfNotNull(cell?.let { serving(atS - 5, it) }, crash(atS, marker), build(atS + 30))

    private class Run(val findings: List<Finding>, val state: ByteArray)

    /** Runs [events] with a tick before each event at its time, as the lane does, and a last tick at [endS]. */
    private fun run(
        events: List<NormalizedEvent>,
        endS: Long? = null,
        context: SimContext = ctx,
        start: ByteArray = analyzer.initialState(),
        subject: CrashCorrelatorAnalyzer = analyzer,
    ): Run {
        var state = start
        val findings = ArrayList<Finding>()
        for (event in events) {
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

    private fun Finding.tag(prefix: String): String? = tags.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)

    @Test
    fun `a restart on a known NR cell gives modem_restart with the last events and the ring-buffer slice`() {
        val old = nas(T - 200)
        val cell = serving(T - 60)
        val lastNas = nas(T - 40)
        val lastCall = call(T - 30)
        val lastSim = sim(T - 20)
        val crashed = crash(T, marker = 41)
        val events = listOf(build(T - 300), old, cell, lastNas, lastCall, lastSim, crashed)

        // The restart waits for the modem build after it.
        assertThat(run(events).findings).isEmpty()
        val found = run(events + build(T + 30)).findings
        assertThat(found.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        val restart = found.single()
        assertThat(restart.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(restart.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(restart.incidentType).isEqualTo(IncidentType.MODEM_CRASHED)
        assertThat(restart.tsElapsedNs).isEqualTo(T * SECOND)
        assertThat(restart.tags).contains(CrashCorrelatorAnalyzer.CRASH_ID_TAG_PREFIX + 41)
        assertThat(restart.tag(CrashCorrelatorAnalyzer.TAG_LAST_CELL)).isEqualTo(clusterKeyOf(cellA))
        assertThat(restart.tag(CrashCorrelatorAnalyzer.TAG_LAST_RRC_NAS)).isEqualTo(lastNas.seq.toString())
        assertThat(restart.tag(CrashCorrelatorAnalyzer.TAG_LAST_CALL)).isEqualTo(lastCall.seq.toString())
        assertThat(restart.tag(CrashCorrelatorAnalyzer.TAG_LAST_SIM)).isEqualTo(lastSim.seq.toString())
        assertThat(restart.tags).doesNotContain(CrashCorrelatorAnalyzer.TAG_NA_TIER)
        // The slice holds the last 120 seconds: not the older NAS event or the first build.
        assertThat(restart.evidenceSeqs)
            .containsAtLeast(crashed.seq, cell.seq, lastNas.seq, lastCall.seq, lastSim.seq)
        assertThat(restart.evidenceSeqs).doesNotContain(old.seq)
        assertThat(restart.tag(CrashCorrelatorAnalyzer.TAG_SLICE)).isEqualTo("5")
        assertThat(restart.cellKey).isEqualTo(cellA)
        assertThat(restart.clusterKey).isEqualTo(clusterKeyOf(cellA))
    }

    @Test
    fun `values the buffer does not hold are unknown and no build after the restart still raises it`() {
        val found = run(listOf(build(T - 10), crash(T, marker = 5)), endS = T + 119).findings
        assertThat(found).isEmpty()
        val raised = run(listOf(build(T - 10), crash(T, marker = 5)), endS = T + 120).findings.single()
        assertThat(raised.reason).isEqualTo(CrashCorrelatorAnalyzer.REASON_RESTART)
        val lastTags = listOf(
            CrashCorrelatorAnalyzer.TAG_LAST_CELL,
            CrashCorrelatorAnalyzer.TAG_LAST_RRC_NAS,
            CrashCorrelatorAnalyzer.TAG_LAST_CALL,
            CrashCorrelatorAnalyzer.TAG_LAST_SIM,
        )
        for (prefix in lastTags) {
            assertWithMessage(prefix).that(raised.tag(prefix)).isEqualTo(CrashCorrelatorAnalyzer.UNKNOWN)
        }
        assertThat(raised.clusterKey).isEqualTo(Finding.NO_CLUSTER)
        // The cell that the crash event reports is used when no serving cell was seen.
        val reported = run(listOf(crash(T, marker = 6, lastCell = cellB)), endS = T + 120).findings.single()
        assertThat(reported.cellKey).isEqualTo(cellB)
    }

    @Test
    fun `a second restart on the same cell within 24 hours gives the low repeat with the restart in one incident`() {
        val first = restart(T, marker = 1)
        val second = restart(T + 5 * HOUR, marker = 2)
        val found = run(listOf(build(T - 100)) + first + second).findings
        assertThat(found.reasons()).containsExactly(
            CrashCorrelatorAnalyzer.REASON_RESTART,
            CrashCorrelatorAnalyzer.REASON_RESTART,
            CrashCorrelatorAnalyzer.REASON_REPEAT,
        ).inOrder()
        val repeat = found.last()
        assertThat(repeat.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(repeat.rawSeverity).isEqualTo(RawSeverity.LOW)
        val pair = found.drop(1)
        assertThat(pair.map { it.clusterKey }.toSet()).containsExactly(clusterKeyOf(cellA))
        assertThat(pair.map { it.tag(CrashCorrelatorAnalyzer.CRASH_ID_TAG_PREFIX) }.toSet()).containsExactly("2")
        assertThat(pair.map { it.tsElapsedNs }.toSet()).hasSize(1)
    }

    @Test
    fun `a restart 25 hours later, on another cell or on an unknown cell gives only modem_restart`() {
        val late = run(listOf(build(T - 100)) + restart(T, 1) + restart(T + 25 * HOUR, 2)).findings
        assertThat(late.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART, CrashCorrelatorAnalyzer.REASON_RESTART)
        val other = run(listOf(build(T - 100)) + restart(T, 1) + restart(T + HOUR, 2, cellB)).findings
        assertThat(other.reasons()).doesNotContain(CrashCorrelatorAnalyzer.REASON_REPEAT)
        val unknown = run(listOf(build(T - 100)) + restart(T, 1, null) + restart(T + HOUR, 2, null)).findings
        assertThat(unknown.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART, CrashCorrelatorAnalyzer.REASON_RESTART)
    }

    @Test
    fun `the same cell is the same cell ID, or the same ARFCN, PCI and TAC without a cell ID`() {
        val key = CrashCorrelatorAnalyzer.matchKeyOf(cellA)
        assertThat(key).isNotNull()
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(cellA.copy(net_type = NetType.NET_TYPE_NR_NSA))).isEqualTo(key)
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(cellA.copy(pci = 200, arfcn = 1))).isEqualTo(key)
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(cellB)).isNotEqualTo(key)
        val noId = cellA.copy(cell_id = 0L)
        val local = CrashCorrelatorAnalyzer.matchKeyOf(noId)
        assertThat(local).isNotNull()
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(noId.copy(tac_or_lac = 0x0102))).isNotEqualTo(local)
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(noId.copy(pci = null))).isNull()
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(noId.copy(arfcn = null))).isNull()
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(noId.copy(tac_or_lac = 0))).isNull()
        assertThat(CrashCorrelatorAnalyzer.matchKeyOf(cellA.copy(net_type = NetType.NET_TYPE_UNSPECIFIED))).isNull()
        // Two restarts on a cell without a cell ID but with the same ARFCN, PCI and TAC repeat.
        val found = run(listOf(build(T - 100)) + restart(T, 1, noId) + restart(T + HOUR, 2, noId)).findings
        assertThat(found.reasons()).contains(CrashCorrelatorAnalyzer.REASON_REPEAT)
    }

    @Test
    fun `restarts that came while NightJar was not running give one info row with their number`() {
        val up = base(T).copy(
            sim = 0,
            source = Source.SOURCE_APP,
            modem_crash = ModemCrash(
                subsystem = "",
                from_state = ModemCrash.ModemState.MODEM_STATE_OFFLINE,
                to_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
                unseen_restarts = 12,
            ),
        )
        val found = run(listOf(up)).findings
        val row = found.single { it.reason == CrashCorrelatorAnalyzer.REASON_UNSEEN }
        assertThat(row.incidentType).isEqualTo(IncidentType.MODEM_CRASHED)
        assertThat(row.formatArgs).containsExactly(FindingFormatArg.Count(12L))
        assertThat(row.tags).contains(CrashCorrelatorAnalyzer.TAG_TIMELINE + "crash_correlator_reason_unseen")
        assertThat(row.tsEpochMs).isEqualTo(WALL0 + T * 1000)
        // A restart event without the number gives no row.
        assertThat(run(listOf(base(T + 1).copy(modem_crash = up.modem_crash!!.copy(unseen_restarts = 0)))).findings).isEmpty()
    }

    @Test
    fun `a made-up crash with a blank subsystem is a restart like a live one`() {
        val madeUp = base(T, Source.SOURCE_APP).copy(
            modem_crash = ModemCrash(
                subsystem = "",
                from_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
                to_state = ModemCrash.ModemState.MODEM_STATE_CRASHED,
            ),
        )
        val found = run(listOf(build(T - 100), madeUp, build(T + 30))).findings
        assertThat(found.reasons()).contains(CrashCorrelatorAnalyzer.REASON_RESTART)
    }

    @Test
    fun `a NightJar restart action 8 seconds before gives no signal, only the self info row`() {
        val events = listOf(
            build(T - 100),
            serving(T - 50),
            journal(T - 9, EnforcementEvent.Phase.PHASE_BEGIN),
            journal(T - 8, EnforcementEvent.Phase.PHASE_COMMITTED),
            crash(T, 3),
            build(T + 30),
        )
        val found = run(events, endS = T + 600).findings
        assertThat(found.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_SELF)
        assertThat(found.single().incidentType).isEqualTo(IncidentType.MODEM_CRASHED)
        assertThat(found.single().tags).contains(CrashCorrelatorAnalyzer.TAG_TIMELINE + "crash_correlator_reason_self")
        assertThat(found.reasons().filter { it in CrashCorrelatorAnalyzer.SIGNAL_REASONS }).isEmpty()
        // An open transaction (no end yet) also covers the restart.
        val open = listOf(
            build(T - 100),
            journal(T - 60, EnforcementEvent.Phase.PHASE_BEGIN, action = "pdc_mcfg_selection"),
            crash(T, 3),
        )
        assertThat(run(open, endS = T + 600).findings.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_SELF)
        // An action that ended 31 seconds before, or a drift report, does not.
        val ended = listOf(
            build(T - 100),
            journal(T - 31, EnforcementEvent.Phase.PHASE_COMMITTED),
            crash(T, 3),
            build(T + 30),
        )
        assertThat(run(ended).findings.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        val drift = listOf(
            build(T - 100),
            journal(T - 5, EnforcementEvent.Phase.PHASE_DRIFT),
            crash(T, 3),
            build(T + 30),
        )
        assertThat(run(drift).findings.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        // A suppressed restart does not count for a later repeat.
        val later = run(events + restart(T + HOUR, 4)).findings
        assertThat(later.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_SELF, CrashCorrelatorAnalyzer.REASON_RESTART)
            .inOrder()
    }

    @Test
    fun `a modem build that differs after the restart gives only the update info row`() {
        val events = listOf(build(T - 100, BUILD_1), serving(T - 50), crash(T, 3), build(T + 40, BUILD_2))
        val found = run(events, endS = T + 600).findings
        assertThat(found.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_UPDATE)
        assertThat(found.single().tags)
            .contains(CrashCorrelatorAnalyzer.TAG_TIMELINE + "crash_correlator_reason_update")
        assertThat(found.single().rawSeverity).isEqualTo(RawSeverity.INFO)
        // The same build, or no known build before, raises the restart.
        assertThat(run(listOf(build(T - 100, BUILD_2), crash(T, 3), build(T + 40, BUILD_2))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        assertThat(run(listOf(crash(T, 3), build(T + 40, BUILD_2))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        // A blank build is no build.
        assertThat(run(listOf(build(T - 100, BUILD_1), crash(T, 3), build(T + 40, "  "))).findings).isEmpty()
    }

    @Test
    fun `a phone process crash gives telephony_app_crash with the process name and the ring-buffer snapshot`() {
        val lastNas = nas(T - 10)
        val events = listOf(serving(T - 20), lastNas, appCrash(T))
        val found = run(events).findings.single()
        assertThat(found.reason).isEqualTo(CrashCorrelatorAnalyzer.REASON_APP)
        assertThat(found.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(found.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(found.formatArgs).containsExactly(FindingFormatArg.Token("com.android.phone"))
        assertThat(found.tags).contains(CrashCorrelatorAnalyzer.TAG_PROCESS + "com.android.phone")
        assertThat(found.tag(CrashCorrelatorAnalyzer.TAG_LAST_RRC_NAS)).isEqualTo(lastNas.seq.toString())
        assertThat(found.evidenceSeqs).containsExactlyElementsIn(events.map { it.seq })
        // IMS counts; another app does not; one crash reported twice counts once.
        assertThat(run(listOf(appCrash(T, ProcessCrash.Process.PROCESS_IMS, ""))).findings.single().formatArgs)
            .containsExactly(FindingFormatArg.Token("ims"))
        assertThat(
            run(listOf(appCrash(T, ProcessCrash.Process.PROCESS_OTHER, "com.android.ims"))).findings,
        ).hasSize(1)
        assertThat(run(listOf(appCrash(T, ProcessCrash.Process.PROCESS_OTHER, "com.example.app"))).findings).isEmpty()
        assertThat(run(listOf(appCrash(T), appCrash(T + 3))).findings).hasSize(1)
        assertThat(run(listOf(appCrash(T), appCrash(T + 30))).findings).hasSize(2)
        // A package name that cannot be a token falls back to the process name.
        val odd = run(listOf(appCrash(T, ProcessCrash.Process.PROCESS_PHONE, "com.android.phone:123456")))
            .findings.single()
        assertThat(odd.formatArgs).containsExactly(FindingFormatArg.Token("com.android.phone"))
    }

    @Test
    fun `a phone process death during NightJar's own restart gives only the self info row`() {
        val restart = CrashCorrelatorAnalyzer.RESTART_FEATURE
        val begin = journal(T - 1, EnforcementEvent.Phase.PHASE_BEGIN, "restart_phone_process", 11L, restart)
            .copy(sim = -1)
        val death = appCrash(T).copy(sim = -1)
        val end = journal(T + 6, EnforcementEvent.Phase.PHASE_COMMITTED, "restart_phone_process", 11L, restart)
            .copy(sim = -1)
        val findings = run(listOf(serving(T - 20), begin, death, end)).findings
        val row = findings.single()
        assertThat(row.reason).isEqualTo(CrashCorrelatorAnalyzer.REASON_SELF)
        assertThat(row.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(row.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(row.incidentType).isEqualTo(IncidentType.MODEM_CRASHED)
        assertThat(row.tags).contains(CrashCorrelatorAnalyzer.TAG_PROCESS + "com.android.phone")
        assertThat(row.tags).contains(CrashCorrelatorAnalyzer.TAG_TIMELINE + CrashCorrelatorAnalyzer.STRING_SELF)
        assertThat(findings.reasons()).doesNotContain(CrashCorrelatorAnalyzer.REASON_APP)

        // An IMS death in the 30 s after the end marker is also NightJar's.
        assertThat(run(listOf(begin, end, appCrash(T + 30, ProcessCrash.Process.PROCESS_IMS, ""))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_SELF)
        // Later than 30 s after the end marker, a crash is a real one again.
        assertThat(run(listOf(begin, end, appCrash(T + 40))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_APP)
        // A drift is a change that NightJar found, not one that it made.
        assertThat(run(listOf(journal(T - 2, EnforcementEvent.Phase.PHASE_DRIFT), appCrash(T))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_APP)
        // Only a restart action explains a phone crash: an automatic reaction (committed or still
        // open) or a radio change just before it does not.
        val avoid = journal(T - 5, EnforcementEvent.Phase.PHASE_BEGIN, "avoid_suspect_cell", 12L, "cell_avoid")
        val avoided = journal(T - 4, EnforcementEvent.Phase.PHASE_COMMITTED, "avoid_suspect_cell", 12L, "cell_avoid")
        assertThat(run(listOf(avoid, avoided, appCrash(T))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_APP)
        assertThat(run(listOf(avoid, appCrash(T))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_APP)
        assertThat(run(listOf(journal(T - 2, EnforcementEvent.Phase.PHASE_COMMITTED), appCrash(T))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_APP)
        // A restart marker still counts as an own change for a modem restart.
        assertThat(run(listOf(begin, crash(T, 70), build(T + 30))).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_SELF)
    }

    @Test
    fun `restart markers survive the state round trip and an older state reads with none`() {
        val restart = CrashCorrelatorAnalyzer.RESTART_FEATURE
        val open = run(listOf(journal(T, EnforcementEvent.Phase.PHASE_BEGIN, "restart_phone_process", 13L, restart))).state
        val decoded = CrashCorrelatorState.decode(open)
        assertThat(decoded.restartTxns).containsExactly(13L)
        assertThat(decoded.lastRestartMarkNs).isEqualTo(T * SECOND)
        assertThat(decoded.encode()).isEqualTo(open)
        // A format 1 state: the same bytes without the two marker fields at the end.
        val old = decoded.copy(restartTxns = emptyList(), lastRestartMarkNs = CrashCorrelatorState.NONE).encode()
        val format1 = old.copyOf(old.size - Int.SIZE_BYTES - Long.SIZE_BYTES).also { it[0] = 1 }
        assertThat(CrashCorrelatorState.decode(format1))
            .isEqualTo(decoded.copy(restartTxns = emptyList(), lastRestartMarkNs = CrashCorrelatorState.NONE))
    }

    @Test
    fun `the ring buffer survives an app restart through the checkpointed state`() {
        val before = listOf(build(T - 100), serving(T - 40), nas(T - 30), call(T - 25))
        val checkpoint = run(before).state
        // A new analyzer instance, as after the app process was killed and started again.
        val restarted = CrashCorrelatorAnalyzer(PROFILE_NAMES)
        val found = run(
            listOf(crash(T - 5, 9), build(T + 25)),
            start = CrashCorrelatorState.decode(checkpoint).encode(),
            subject = restarted,
        ).findings.single()
        assertThat(found.evidenceSeqs).containsAtLeastElementsIn(before.drop(1).map { it.seq })
        assertThat(found.tag(CrashCorrelatorAnalyzer.TAG_LAST_CALL)).isEqualTo(before.last().seq.toString())
    }

    @Test
    fun `the ring buffer keeps at most 120 seconds and 4000 events and counts what the limit drops`() {
        val many = (0 until 4_100).map { k -> base(0).copy(
            ts_elapsed_ns = T * SECOND + k * 1_000_000L,
            call_state_changed = CallStateChanged(),
        ) }
        val state = CrashCorrelatorState.decode(run(many).state)
        assertThat(state.ring).hasSize(CrashCorrelatorAnalyzer.RING_MAX_EVENTS)
        assertThat(state.ringOverflow).isEqualTo(100L)
        assertThat(state.ring.first().seq).isEqualTo(many[100].seq)
        val aged = CrashCorrelatorState.decode(run(listOf(call(T), call(T + 60), call(T + 121))).state)
        assertThat(aged.ring.map { it.tsNs }).containsExactly((T + 60) * SECOND, (T + 121) * SECOND).inOrder()
        val withCrash = run(many + crash(T + 5, 77), endS = T + 200).findings.single()
        assertThat(withCrash.tag(CrashCorrelatorAnalyzer.TAG_RING_DROPPED)).isNotNull()
    }

    @Test
    fun `tier T5 framework-only evidence is raised and the detail marks modem logs as not available`() {
        val events = listOf(serving(T - 30, source = Source.SOURCE_FW), call(T - 20), crash(T, 12))
        val found = run(events, endS = T + 120).findings.single()
        assertThat(found.reason).isEqualTo(CrashCorrelatorAnalyzer.REASON_RESTART)
        assertThat(found.tags).contains(CrashCorrelatorAnalyzer.TAG_NA_TIER)
        val withLog = run(listOf(nas(T - 30, Source.SOURCE_F3), crash(T, 12)), endS = T + 120).findings.single()
        assertThat(withLog.tags).doesNotContain(CrashCorrelatorAnalyzer.TAG_NA_TIER)
    }

    @Test
    fun `three restarts in 24 hours on any cells give restart_rate_high once in the window`() {
        val events = listOf(build(T - 100)) + restart(T, 1, cellA) + restart(T + HOUR, 2, cellB) + restart(
            T + 2 * HOUR,
            3,
            cellC,
        ) +
            restart(T + 3 * HOUR, 4, cellA.copy(cell_id = 0x1234504L, pci = 104))
        val found = run(events).findings
        assertThat(found.count { it.reason == CrashCorrelatorAnalyzer.REASON_RATE }).isEqualTo(1)
        val rate = found.first { it.reason == CrashCorrelatorAnalyzer.REASON_RATE }
        assertThat(rate.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(rate.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(rate.tags).contains(CrashCorrelatorAnalyzer.CRASH_ID_TAG_PREFIX + 3)
        assertThat(found.reasons()).doesNotContain(CrashCorrelatorAnalyzer.REASON_REPEAT)
    }

    @Test
    fun `one crash seen twice counts once and other changes are not restarts`() {
        val twice = listOf(
            build(T - 100),
            crash(T, 20),
            crash(T + 5, 0, devcoredump = true, to = ModemCrash.ModemState.MODEM_STATE_UNSPECIFIED),
            build(T + 30),
        )
        assertThat(run(twice).findings.reasons()).containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        assertThat(run(listOf(crash(T, 20), crash(T + 300, 20)), endS = T + 600).findings).hasSize(1)
        // Another subsystem, a clean stop, a low confidence or an unknown confidence crash.
        val none = listOf(
            crash(T, 30, subsystem = "adsp"),
            crash(T + 100, 31, to = ModemCrash.ModemState.MODEM_STATE_OFFLINE),
            crash(T + 200, 32, confidence = Confidence.CONFIDENCE_LOW),
            crash(T + 300, 33, confidence = Confidence.CONFIDENCE_UNSPECIFIED),
        )
        assertThat(run(none, endS = T + 1_000).findings).isEmpty()
        // A devcoredump alone is a restart.
        assertThat(
            run(
                listOf(crash(T, 40, to = ModemCrash.ModemState.MODEM_STATE_UNSPECIFIED, devcoredump = true)),
                endS = T + 120,
            ).findings,
        ).hasSize(1)
    }

    @Test
    fun `modem names come from the device profile and an unknown device takes no restart as a modem restart`() {
        val restart = listOf(build(T - 100), crash(T, 60), build(T + 30))
        assertThat(run(restart, endS = T + 120).findings.reasons())
            .containsExactly(CrashCorrelatorAnalyzer.REASON_RESTART)
        for (names in listOf(Optional.empty<ModemSubsystems>(), Optional.of(ModemSubsystems { emptySet() }))) {
            val unknown = CrashCorrelatorAnalyzer(names)
            val none = run(restart, endS = T + 120, start = unknown.initialState(), subject = unknown).findings
            assertThat(none).isEmpty()
            val blank = run(listOf(crash(T, 61, subsystem = "")), endS = T + 120, subject = unknown).findings
            assertThat(blank).isEmpty()
        }
        // Another device whose profile names the modem "modem": "mss" is then not the modem.
        val other = CrashCorrelatorAnalyzer(Optional.of(ModemSubsystems { setOf("modem") }))
        val mss = run(listOf(crash(T, 62)), endS = T + 120, start = other.initialState(), subject = other).findings
        assertThat(mss).isEmpty()
        val modem = run(listOf(crash(T, 63, subsystem = " MODEM ")), endS = T + 120, subject = other).findings
        assertThat(modem).hasSize(1)
        // With known names, a crash event that gives no subsystem name still counts.
        assertThat(run(listOf(crash(T, 64, subsystem = "")), endS = T + 120).findings).hasSize(1)
    }

    @Test
    fun `a device reboot drops the waiting restart`() {
        val rebooted = run(listOf(build(T - 100), crash(T, 50), serving(10)), endS = 1_000).findings
        assertThat(rebooted).isEmpty()
    }

    @Test
    fun `the state round-trips and broken state never throws`() {
        val mid = run(
            listOf(
                build(T - 100),
                serving(T - 50),
                journal(T - 40, EnforcementEvent.Phase.PHASE_BEGIN),
                nas(T - 10),
                crash(T, 60),
            ),
        ).state
        val decoded = CrashCorrelatorState.decode(mid)
        assertThat(decoded.pending).isNull()
        val waiting = run(listOf(build(T - 100), serving(T - 50), crash(T, 61))).state
        assertThat(CrashCorrelatorState.decode(waiting).pending).isNotNull()
        for (bytes in listOf(mid, waiting)) assertThat(CrashCorrelatorState.decode(bytes).encode()).isEqualTo(bytes)
        for (bytes in listOf(ByteArray(0), byteArrayOf(9), waiting.copyOf(waiting.size - 1), waiting + 0)) {
            assertThat(CrashCorrelatorState.decode(bytes)).isEqualTo(CrashCorrelatorState())
            analyzer.onEvent(crash(T), ctx, bytes, T * SECOND)
            analyzer.onTick(ctx, bytes, T * SECOND)
        }
        assertThat(analyzer.onEvent(crash(-1), ctx, mid, 0).state).isEqualTo(mid)
        assertThat(analyzer.onTick(ctx, analyzer.initialState(), SECOND).state).isEqualTo(analyzer.initialState())
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(AnalyzerDescriptorYaml.decode(CrashCorrelatorDescriptor.YAML)).isEqualTo(asset)
        assertThat(analyzer.meta.requires).isEqualTo(asset.requires.all.toSet())
        assertThat(asset.signals.map { it.key }).containsExactlyElementsIn(CrashCorrelatorAnalyzer.REASONS)
        assertThat(asset.gates).isEmpty()
        // The info rows reach the timeline but never raise a verdict.
        for (reason in listOf(CrashCorrelatorAnalyzer.REASON_SELF, CrashCorrelatorAnalyzer.REASON_UPDATE)) {
            assertWithMessage(reason).that(asset.incidentTypeFor(reason)).isEqualTo(IncidentType.MODEM_CRASHED)
            assertWithMessage(reason).that(asset.signalFor(reason)?.resolvedClass).isEqualTo(SignalClass.CORROBORATION)
        }
        for (reason in CrashCorrelatorAnalyzer.SIGNAL_REASONS) {
            assertWithMessage(reason).that(asset.incidentTypeFor(reason)).isEqualTo(IncidentType.MODEM_CRASHED)
        }
    }

    @Test
    fun `a missing required capability blocks the analyzer and every reason names a string`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        val compiled = BundledAnalyzers.compile(STEM, mapOf(CrashCorrelatorAnalyzer.ID to analyzer))
        assertThat(ActivationPlanner.evaluate(listOf(compiled), activationInputs(asset)).activeIds)
            .containsExactly(CrashCorrelatorAnalyzer.ID)
        val strings = BundledAnalyzers.stringNames(CrashCorrelatorAnalyzer.ID)
        assertThat(asset.unavailable).isNotEmpty()
        for (reason in asset.unavailable) {
            assertWithMessage(reason.resourceName).that(strings).contains(reason.resourceName)
            for (id in asset.requires.all) {
                val blockers = ActivationPlanner.evaluate(
                    listOf(compiled),
                    activationInputs(asset, mapOf(id.value to reason.state.status)),
                )
                    .of(CrashCorrelatorAnalyzer.ID)?.blockers.orEmpty()
                if (reason.state.status == AvailabilityStatus.DEGRADED) {
                    assertWithMessage("${id.value} degraded").that(blockers).isEmpty()
                } else {
                    assertWithMessage("${id.value} ${reason.state.status}")
                        .that(blockers)
                        .contains(Blocker(BlockReason.CAPABILITY_UNAVAILABLE, id.value))
                }
            }
        }
        // With every restart source unavailable, nothing can run it.
        val noSource = asset.requires.any.associate { it.value to AvailabilityStatus.UNAVAILABLE }
        assertThat(ActivationPlanner.evaluate(listOf(compiled), activationInputs(asset, noSource)).activeIds).isEmpty()
        // One restart source is enough.
        val oneSource = noSource - asset.requires.any.first().value
        assertThat(ActivationPlanner.evaluate(listOf(compiled), activationInputs(asset, oneSource)).activeIds)
            .containsExactly(CrashCorrelatorAnalyzer.ID)
    }

    @Test
    fun `deadline is the end of the build wait of a pending restart`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
        val at = 100L * 1_000_000_000L
        val pending = PendingRestart(
            crashId = 1L,
            atNs = at,
            wallMs = 0L,
            confidence = 0,
            matchKey = "",
            cluster = "crash-1",
            cell = ByteArray(0),
            tags = emptyList(),
            evidence = listOf(1L),
            basebandBefore = "",
        )
        val state = CrashCorrelatorState(pending = pending, lastEventNs = at).encode()
        val deadline = analyzer.nextDeadlineNs(state, at)
        assertThat(deadline).isEqualTo(at + CrashCorrelatorAnalyzer.BUILD_WAIT_NS)
        assertThat(analyzer.onTick(ctx, state, deadline!! - 1).state).isEqualTo(state)
        assertThat(analyzer.onTick(ctx, state, deadline).state).isNotEqualTo(state)
    }

    @Test
    fun `past restarts set no deadline because a tick only drops them`() {
        val at = 100L * 1_000_000_000L
        val state = CrashCorrelatorState(history = listOf(PastRestart("cell", at)), lastEventNs = at).encode()
        assertThat(analyzer.nextDeadlineNs(state, at)).isNull()
    }

    private companion object {
        const val STEM = "crash-correlator"
        const val SECOND = 1_000_000_000L
        const val HOUR = 3_600L
        const val T = 10_000L
        const val WALL0 = 1_795_200_000_000L
        const val BUILD_1 = "MPSS.TEST.1.0"
        const val BUILD_2 = "MPSS.TEST.2.0"
    }
}

/** The modem subsystem names of the generic Qualcomm device profile. */
private val PROFILE_NAMES: Optional<ModemSubsystems> =
    Optional.of(ModemSubsystems { setOf("mss", "modem", "mpss") })
