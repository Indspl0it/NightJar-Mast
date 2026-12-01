package dev.nightjar.mast.detection.analyzers.lower_layer_loop.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.CellEvent
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.Fix
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer.Motion
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer.TaPart
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopState
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.SiDay
import dev.nightjar.mast.detection.analyzers.lower_layer_loop.TaSample
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic cells (test network 001-01) and synthetic positions in the open sea near 0.5 N, 0.5 E.

class LowerLayerLoopAnalyzerTest {
    private val analyzer = LowerLayerLoopAnalyzer()
    private var seq = 0L
    private var state = analyzer.initialState()

    private fun envelope(ms: Long, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = ms * NS_PER_MS,
            sim = 0,
            source = Source.SOURCE_FW,
            confidence = confidence,
            backend = "qualcomm",
            ts_wall_ms = wallMs + ms,
            schema_minor = 1,
        )
    }

    private var wallMs = BASE_WALL_MS

    private fun cell(ms: Long, rsrp: Int = -88, ta: Int? = null, key: CellKey = LTE) =
        envelope(ms).copy(cell_observed = CellObserved(cell = key, serving = true, rsrp = rsrp, timing_advance = ta))

    private fun rrc(ms: Long, kind: RrcEventObserved.Kind, net: NetType = NetType.NET_TYPE_LTE, ta: Int? = null) =
        envelope(ms).copy(rrc_event_observed = RrcEventObserved(kind = kind, net_type = net, ta_value = ta))

    private fun gnss(ms: Long, latE7: Int = BASE_LAT_E7, accuracy: Int = 8) = envelope(ms).copy(
        position_observed = PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_GNSS,
            lat_e7 = latE7,
            lon_e7 = BASE_LON_E7,
            accuracy_m = accuracy,
            valid = true,
        ),
    )

    private fun feed(vararg events: NormalizedEvent): List<Finding> {
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, simContext(), state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun goodSignal(startMs: Long = 0): Array<NormalizedEvent> =
        arrayOf(cell(startMs, -90), cell(startMs + 1_000, -88), cell(startMs + 2_000, -86))

    /** Satellite fixes that do not move: the phone is stationary. */
    private fun stillFixes(startMs: Long): Array<NormalizedEvent> = arrayOf(gnss(startMs), gnss(startMs + 10_000))

    /** Satellite fixes 150 m apart in 10 s: 15 m/s. */
    private fun movingFixes(startMs: Long): Array<NormalizedEvent> =
        arrayOf(gnss(startMs), gnss(startMs + 10_000, BASE_LAT_E7 + METRES_150_E7))

    private fun modemRestart(ms: Long) = envelope(ms).copy(
        sim = -1,
        source = Source.SOURCE_SYSFS,
        modem_crash = ModemCrash(
            subsystem = "mss",
            from_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
            to_state = ModemCrash.ModemState.MODEM_STATE_OFFLINE,
        ),
    )

    private fun gap(ms: Long) = envelope(ms).copy(
        sim = -1,
        source = Source.SOURCE_BRIDGE,
        monitoring_gap = MonitoringGap(
            start_elapsed_ns = (ms - 20_000) * NS_PER_MS,
            end_elapsed_ns = ms * NS_PER_MS,
            reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
        ),
    )

    @Test
    fun `no state has a time deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(5, 5, 5), 0L)).isNull()
    }

    @Test
    fun `failures right after a modem restart give nothing`() {
        feed(*goodSignal())
        feed(modemRestart(3_000))
        feed(*goodSignal(4_000))
        val findings = feed(
            rrc(10_000, RrcEventObserved.Kind.KIND_RLF),
            rrc(20_000, RrcEventObserved.Kind.KIND_RLF),
            rrc(30_000, RrcEventObserved.Kind.KIND_RLF),
        )
        assertThat(findings).isEmpty()
    }

    @Test
    fun `failures right after a monitoring gap give nothing`() {
        feed(*goodSignal())
        feed(gap(3_000))
        feed(*goodSignal(4_000))
        val findings = feed(
            rrc(10_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            rrc(11_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            rrc(12_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            rrc(13_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            rrc(14_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
        )
        assertThat(findings).isEmpty()
    }

    @Test
    fun `a restart clears the failures before it and a loop after the settle time still gives a finding`() {
        feed(*goodSignal())
        val before = (1..4).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        feed(*before.toTypedArray())
        feed(modemRestart(30_000))
        feed(*goodSignal(31_000))
        // One failure after the settle time: the four before the restart do not count.
        assertThat(feed(rrc(200_000, RrcEventObserved.Kind.KIND_RACH_FAILURE))).isEmpty()
        val after = (1..4).map { rrc(200_000L + it * 10_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        val findings = feed(*after.toTypedArray())
        assertThat(findings.single().reason).isEqualTo(LowerLayerLoopAnalyzer.REASON_LOOP)
    }

    @Test
    fun `the descriptor consumes the modem restart and the monitoring gap`() {
        val consumes = BundledAnalyzers.descriptor(STEM).consumes
        assertThat(consumes).containsAtLeast("ModemCrash", "MonitoringGap")
    }

    @Test
    fun `radio link failures do not give a loop`() {
        feed(*goodSignal())
        val rlfs = (1..8).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RLF) }
        assertThat(feed(*rlfs.toTypedArray())).isEmpty()
    }

    @Test
    fun `five random access failures also give a loop and four do not`() {
        feed(*goodSignal())
        val four = (1..4).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*four.toTypedArray())).isEmpty()
        assertThat(feed(rrc(20_000, RrcEventObserved.Kind.KIND_RACH_FAILURE)).single().reason)
            .isEqualTo(LowerLayerLoopAnalyzer.REASON_LOOP)
    }

    @Test
    fun `failures on a weak signal or without enough samples give nothing`() {
        feed(cell(0, -110), cell(1_000, -112), cell(2_000, -111))
        val weak = (1..5).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*weak.toTypedArray())).isEmpty()

        state = analyzer.initialState()
        feed(cell(0, -88))
        val few = (1..5).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*few.toTypedArray())).isEmpty()
    }

    @Test
    fun `failures spread over more than five minutes give nothing`() {
        feed(*goodSignal())
        val findings = feed(
            rrc(10_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            rrc(200_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
            cell(310_000, -88), cell(311_000, -88), cell(312_000, -88),
            rrc(400_000, RrcEventObserved.Kind.KIND_RACH_FAILURE),
        )
        assertThat(findings).isEmpty()
    }

    @Test
    fun `a loop is reported once per window`() {
        feed(*goodSignal())
        val rlfs = (1..6).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*rlfs.toTypedArray())).hasSize(1)
    }

    @Test
    fun `airplane mode and a NightJar action stop the loop finding`() {
        feed(*goodSignal())
        feed(envelope(5_000).copy(radio_power_changed = RadioPowerChanged(airplane_mode = false, radio_on = true)))
        val rlfs = (1..5).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*rlfs.toTypedArray())).isEmpty()

        state = analyzer.initialState()
        feed(*goodSignal())
        feed(envelope(5_000).copy(enforcement_event = EnforcementEvent(txn_id = 7, phase = EnforcementEvent.Phase.PHASE_COMMITTED)))
        val again = (1..5).map { rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE) }
        assertThat(feed(*again.toTypedArray())).isEmpty()
    }

    @Test
    fun `radio data below medium confidence is not counted`() {
        feed(*goodSignal())
        val low = (1..5).map {
            rrc(10_000L + it * 1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE).copy(confidence = Confidence.CONFIDENCE_LOW)
        }
        assertThat(feed(*low.toTypedArray())).isEmpty()
    }

    @Test
    fun `a timing advance jump of eighteen steps while stationary is a weak tower signal`() {
        feed(*stillFixes(0))
        val findings = feed(cell(12_000, ta = 3), cell(14_000, ta = 21))

        val finding = findings.single()
        assertThat(finding.reason).isEqualTo(LowerLayerLoopAnalyzer.REASON_TA)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.tags).containsAtLeast(LowerLayerLoopAnalyzer.TAG_TA_FROM + "3", LowerLayerLoopAnalyzer.TAG_TA_TO + "21")
    }

    @Test
    fun `the same timing advance jump while moving at 15 metres a second gives nothing`() {
        feed(*movingFixes(0))
        assertThat(LowerLayerLoopAnalyzer.motion(LowerLayerLoopState.decode(state).fixes, 12_000 * NS_PER_MS))
            .isEqualTo(Motion.MOVING)
        assertThat(feed(cell(12_000, ta = 3), cell(14_000, ta = 21))).isEmpty()
    }

    @Test
    fun `without a recent satellite fix the motion is unknown and the jump gives nothing`() {
        assertThat(feed(cell(0, ta = 3), cell(2_000, ta = 21))).isEmpty()
        state = analyzer.initialState()
        feed(*stillFixes(0))
        // The newest fix is 40 s old.
        assertThat(feed(cell(50_000, ta = 3), cell(52_000, ta = 21))).isEmpty()
    }

    @Test
    fun `a small jump, a slow jump or a jump on another cell gives nothing`() {
        feed(*stillFixes(0))
        assertThat(feed(cell(11_000, ta = 3), cell(12_000, ta = 12))).isEmpty()
        assertThat(feed(cell(13_000, ta = 3), cell(19_000, ta = 30))).isEmpty()
        val other = LTE.copy(cell_id = 257)
        assertThat(feed(cell(20_000, ta = 30), cell(21_000, ta = 3, key = other))).isEmpty()
    }

    @Test
    fun `a timing advance command from the modem also counts on the serving cell`() {
        feed(*stillFixes(0))
        feed(cell(11_000, ta = 4))
        val findings = feed(rrc(13_000, RrcEventObserved.Kind.KIND_TA_COMMAND, ta = 31))
        assertThat(findings.single().reason).isEqualTo(LowerLayerLoopAnalyzer.REASON_TA)
    }

    @Test
    fun `on 5G standalone the timing advance part is not measured and never passed`() {
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_NR_SA, null)).isEqualTo(TaPart.NOT_MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_NR_SA, Int.MAX_VALUE)).isEqualTo(TaPart.NOT_MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_NR_NSA, 5)).isEqualTo(TaPart.NOT_MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_LTE, Int.MAX_VALUE)).isEqualTo(TaPart.NOT_MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_LTE, 21)).isEqualTo(TaPart.MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_GSM, 63)).isEqualTo(TaPart.MEASURED)
        assertThat(LowerLayerLoopAnalyzer.taPart(NetType.NET_TYPE_GSM, 64)).isEqualTo(TaPart.NOT_MEASURED)

        feed(*stillFixes(0))
        val findings = feed(
            cell(12_000, ta = 3, key = NR),
            cell(14_000, ta = 21, key = NR),
            cell(15_000, ta = Int.MAX_VALUE, key = NR),
        )
        assertThat(findings).isEmpty()
        assertThat(LowerLayerLoopState.decode(state).ta).isNull()
    }

    @Test
    fun `one weak timing advance signal alone stays information only`() {
        val descriptor = analyzer.descriptor
        assertThat(descriptor.signalClassFor(LowerLayerLoopAnalyzer.REASON_TA, RawSeverity.LOW)).isEqualTo(SignalClass.WEAK)
        assertThat(descriptor.signals.single { it.key == LowerLayerLoopAnalyzer.REASON_TA }.raw).isEqualTo(RawSeverity.LOW)
        for (reason in LowerLayerLoopAnalyzer.REASONS - LowerLayerLoopAnalyzer.REASON_TA) {
            assertWithMessage(reason).that(descriptor.signalClassFor(reason, RawSeverity.LOW)).isEqualTo(SignalClass.MEDIUM)
        }
    }

    @Test
    fun `system information reads far above the usual rate of the cell give a loop`() {
        // Three earlier days, each 1 hour on the cell with 12 reads: 1 read per 5 minutes.
        val today = BASE_WALL_MS / MS_PER_DAY
        val days = (1..3).map { SiDay(today - it, 12, HOUR_NS) }
        feed(cell(0))
        val cluster = LowerLayerLoopState.decode(state).cell
        state = LowerLayerLoopState.decode(state).copy(siDays = mapOf(cluster to days)).encode()

        val ten = (1..10).map { rrc(1_000L + it * 10_000, RrcEventObserved.Kind.KIND_SI_REACQUIRE) }
        assertThat(feed(*ten.toTypedArray())).isEmpty()
        val findings = feed(rrc(120_000, RrcEventObserved.Kind.KIND_SI_REACQUIRE))
        val finding = findings.single()
        assertThat(finding.reason).isEqualTo(LowerLayerLoopAnalyzer.REASON_SI)
        assertThat(finding.tags).containsAtLeast(LowerLayerLoopAnalyzer.TAG_SI_COUNT + "11", LowerLayerLoopAnalyzer.TAG_SI_USUAL + "1.00")
        // Not rate based: the learning cap only holds rate-based findings, so this one is never
        // capped. The per-cell history above is its learning period.
        assertThat(finding.rateBased).isFalse()
    }

    @Test
    fun `without three earlier days of history the reads give nothing`() {
        val today = BASE_WALL_MS / MS_PER_DAY
        feed(cell(0))
        val cluster = LowerLayerLoopState.decode(state).cell
        val days = listOf(SiDay(today - 1, 12, HOUR_NS), SiDay(today - 2, 12, HOUR_NS), SiDay(today - 9, 12, HOUR_NS))
        state = LowerLayerLoopState.decode(state).copy(siDays = mapOf(cluster to days)).encode()
        val many = (1..30).map { rrc(1_000L + it * 5_000, RrcEventObserved.Kind.KIND_SI_REACQUIRE) }
        assertThat(feed(*many.toTypedArray())).isEmpty()
    }

    @Test
    fun `the usual rate is the median of the earlier days with enough serving time`() {
        val today = 100L
        val days = listOf(
            SiDay(99, 12, HOUR_NS),
            SiDay(98, 24, HOUR_NS),
            SiDay(97, 36, HOUR_NS),
            // Too little serving time, too old, and today: not counted.
            SiDay(96, 1_000, 60_000_000_000L),
            SiDay(90, 1_000, HOUR_NS),
            SiDay(100, 1_000, HOUR_NS),
        )
        assertThat(LowerLayerLoopAnalyzer.usualSiRate(days, today)).isWithin(1e-9).of(2.0)
        assertThat(LowerLayerLoopAnalyzer.usualSiRate(days.take(2), today)).isNull()
    }

    @Test
    fun `the daily history keeps at most the newest cells and seven days`() {
        var days: Map<String, List<SiDay>> = emptyMap()
        for (i in 0 until LowerLayerLoopState.MAX_CELLS + 5) days = LowerLayerLoopAnalyzer.addToDay(days, "cell$i", 100L + i, 1, 0L)
        assertThat(days).hasSize(LowerLayerLoopState.MAX_CELLS)
        assertThat(days).doesNotContainKey("cell0")
        var one: Map<String, List<SiDay>> = emptyMap()
        for (d in 0L..20L) one = LowerLayerLoopAnalyzer.addToDay(one, "c", d, 1, 0L)
        assertThat(one.getValue("c").map { it.day }).containsExactlyElementsIn((13L..20L).toList())
    }

    @Test
    fun `serving time is added to the day of the serving cell`() {
        feed(cell(0), cell(60_000), cell(120_000))
        val decoded = LowerLayerLoopState.decode(state)
        val day = decoded.siDays.getValue(decoded.cell).single()
        assertThat(day.servingNs).isEqualTo(120_000 * NS_PER_MS)
    }

    @Test
    fun `motion uses the oldest and newest fix of the last 30 seconds`() {
        val still = listOf(Fix(0, BASE_LAT_E7, BASE_LON_E7), Fix(10 * NS_PER_S, BASE_LAT_E7 + 50, BASE_LON_E7))
        assertThat(LowerLayerLoopAnalyzer.motion(still, 12 * NS_PER_S)).isEqualTo(Motion.STATIONARY)
        assertThat(LowerLayerLoopAnalyzer.motion(still.take(1), 12 * NS_PER_S)).isEqualTo(Motion.UNKNOWN)
        val walking = listOf(Fix(0, BASE_LAT_E7, BASE_LON_E7), Fix(10 * NS_PER_S, BASE_LAT_E7 + 1_800, BASE_LON_E7))
        assertThat(LowerLayerLoopAnalyzer.motion(walking, 12 * NS_PER_S)).isEqualTo(Motion.UNKNOWN)
    }

    @Test
    fun `a satellite fix that is not usable is skipped`() {
        feed(gnss(0, accuracy = 300), gnss(1_000).copy(position_observed = PositionObserved(valid = false)))
        assertThat(LowerLayerLoopState.decode(state).fixes).isEmpty()
    }

    @Test
    fun `the state survives encoding and broken bytes give an empty state`() {
        val full = LowerLayerLoopState(
            cell = "c1",
            cellBytes = byteArrayOf(1, 2, 3),
            cellNr = true,
            cellTaCapable = false,
            servingSinceNs = 5,
            rach = listOf(CellEvent(1, 2, "c1")),
            rlf = listOf(CellEvent(3, 4, "c1")),
            si = listOf(CellEvent(7, 8, "c1")),
            siDays = mapOf("c1" to listOf(SiDay(100, 3, 9))),
            ta = TaSample(9, 10, "c1", 21),
            fixes = listOf(Fix(11, 1, 2)),
            lastLoopReportNs = 12,
            radioOff = true,
            openTxns = listOf(13),
            lastEventNs = 14,
            lastWallMs = 15,
        )
        assertThat(LowerLayerLoopState.decode(full.encode())).isEqualTo(full)
        assertThat(LowerLayerLoopState.decode(byteArrayOf(9, 9, 9))).isEqualTo(LowerLayerLoopState())
        assertThat(LowerLayerLoopState.decode(full.encode() + byteArrayOf(0))).isEqualTo(LowerLayerLoopState())
    }

    @Test
    fun `the elapsed clock going back clears the windows but keeps the daily history`() {
        feed(*goodSignal(100_000))
        feed(rrc(110_000, RrcEventObserved.Kind.KIND_RACH_FAILURE), rrc(111_000, RrcEventObserved.Kind.KIND_RACH_FAILURE))
        val before = LowerLayerLoopState.decode(state)
        feed(rrc(1_000, RrcEventObserved.Kind.KIND_RACH_FAILURE))
        val after = LowerLayerLoopState.decode(state)
        assertThat(after.rach.size).isAtMost(1)
        assertThat(after.siDays).isEqualTo(before.siDays)
    }

    @Test
    fun `the descriptor matches the asset, compiles and names only existing strings`() {
        assertThat(analyzer.descriptor).isEqualTo(BundledAnalyzers.descriptor(STEM))
        assertThat(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text(STEM))).isEqualTo(analyzer.descriptor)
        val compiled = BundledAnalyzers.compile(STEM, mapOf(LowerLayerLoopAnalyzer.ID to analyzer))
        assertThat(compiled.id).isEqualTo(LowerLayerLoopAnalyzer.ID)
        assertThat(analyzer.descriptor.signals.map { it.key }).containsExactlyElementsIn(LowerLayerLoopAnalyzer.REASONS).inOrder()
        val strings = BundledAnalyzers.stringNames(DETECTOR)
        val refs = analyzer.descriptor.unavailable.map { it.reason.value } +
            analyzer.descriptor.reasonStrings.values.flatMap { listOf(it.title.value, it.summary.value) }
        for (ref in refs) {
            val name = ref.removePrefix("@string/")
            assertWithMessage(name).that(strings).contains(name)
        }
    }

    private companion object {
        const val STEM = "lower-layer-loop"
        const val DETECTOR = "lower_layer_loop"
        const val NS_PER_MS = 1_000_000L
        const val NS_PER_S = 1_000_000_000L
        const val MS_PER_DAY = 86_400_000L
        const val HOUR_NS = 3_600_000_000_000L
        const val BASE_WALL_MS = 1_800_000_000_000L
        const val BASE_LAT_E7 = 5_000_000
        const val BASE_LON_E7 = 5_000_000

        /** About 150 m of latitude. */
        const val METRES_150_E7 = 13_490

        val LTE = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
        val NR = CellKey(net_type = NetType.NET_TYPE_NR_SA, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 4_096)
    }
}
