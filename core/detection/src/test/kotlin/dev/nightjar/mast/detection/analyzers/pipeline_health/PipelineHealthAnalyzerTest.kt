package dev.nightjar.mast.detection.analyzers.pipeline_health

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.checkUnavailableStates
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test

class PipelineHealthAnalyzerTest {
    private val analyzer = PipelineHealthAnalyzer()
    private val ctx = replaySimContext()
    private var seq = 0L

    private fun base(
        atS: Long,
        sim: Int = 0,
        source: Source = Source.SOURCE_F3,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atS * SECOND,
        sim = sim,
        source = source,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = 1_795_200_000_000L + atS * 1000,
    )

    private fun health(atS: Long, component: PipelineHealth.Component, state: PipelineHealth.State) =
        base(atS, sim = -1, source = Source.SOURCE_BRIDGE, confidence = Confidence.CONFIDENCE_HIGH)
            .copy(pipeline_health = PipelineHealth(component = component, state = state))

    private fun bridge(
        atS: Long,
        state: PipelineHealth.State = PipelineHealth.State.STATE_OK,
    ) = health(atS, PipelineHealth.Component.COMPONENT_BRIDGE, state)

    private fun reg(
        atS: Long,
        state: RegistrationState.State = RegistrationState.State.STATE_REGISTERED_HOME,
        confidence: Confidence = Confidence.CONFIDENCE_LOW,
    ) =
        base(atS, source = Source.SOURCE_QMI, confidence = confidence)
            .copy(registration_state = RegistrationState(state = state, net_type = NetType.NET_TYPE_NR_SA))

    private fun frame(atS: Long, sim: Int = 0) = base(atS, sim = sim, source = Source.SOURCE_META)
        .copy(encrypted_log_meta = EncryptedLogMeta(log_code = 0xB821, length = 40))

    private fun nas(
        atS: Long,
        source: Source = Source.SOURCE_F3,
        confidence: Confidence = Confidence.CONFIDENCE_LOW,
        sim: Int = 0,
    ) =
        base(atS, sim = sim, source = source, confidence = confidence).copy(
            nas_procedure_observed = NasProcedureObserved(
                procedure = NasProcedureObserved.Procedure.PROCEDURE_TAU_ACCEPT,
            ),
        )

    private fun airplane(atS: Long, on: Boolean) = base(
        atS,
        sim = -1,
        source = Source.SOURCE_FW,
        confidence = Confidence.CONFIDENCE_HIGH,
    )
        .copy(radio_power_changed = RadioPowerChanged(airplane_mode = on, radio_on = !on))

    private fun frames(fromS: Long, toS: Long, everyS: Long = 20): List<NormalizedEvent> = (fromS..toS step everyS)
        .map { frame(it) }

    private fun cellEvent(atS: Long, source: Source = Source.SOURCE_F3) =
        base(atS, source = source).copy(cell_observed = CellObserved(serving = true))

    private fun List<Finding>.noNas(): List<String> =
        filter { it.reason == PipelineHealthAnalyzer.NO_NAS_5MIN }.map { it.phase() }

    private class Run(val findings: List<Finding>, val state: ByteArray)

    /** Runs [events] with a tick before each event at its time, as the lane does, and a last tick at [endS]. */
    private fun run(
        events: List<NormalizedEvent>,
        endS: Long? = null,
        context: SimContext = ctx,
        start: ByteArray = analyzer.initialState(),
    ): Run {
        var state = start
        val findings = ArrayList<Finding>()
        for (event in events) {
            val tick = analyzer.onTick(context, state, event.ts_elapsed_ns)
            state = tick.state
            findings += tick.findings
            val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        if (endS != null) {
            val tick = analyzer.onTick(context, state, endS * SECOND)
            state = tick.state
            findings += tick.findings
        }
        return Run(findings, state)
    }

    private fun Finding.phase(): String = tags.first { it.startsWith("blind_spot:") }

    @Test
    fun `the bridge up with no modem log frame for 60 seconds starts a silent-logs blind spot`() {
        assertThat(run(listOf(bridge(T)), endS = T + 59).findings).isEmpty()
        val found = run(listOf(bridge(T)), endS = T + 60).findings
        assertThat(found.map { it.reason to it.phase() })
            .containsExactly(PipelineHealthAnalyzer.DIAG_SILENT to PipelineHealthAnalyzer.TAG_START)
        val finding = found.single()
        assertThat(finding.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(finding.incidentType).isEqualTo(IncidentType.INFO_ONLY)
        assertThat(finding.evidenceSeqs).isNotEmpty()
        // A frame ends it, with the length of the blind spot.
        val started = run(listOf(bridge(T)), endS = T + 60)
        val ended = run(listOf(frame(T + 90)), start = started.state).findings
        assertThat(ended.map { it.reason to it.phase() })
            .containsExactly(PipelineHealthAnalyzer.DIAG_SILENT to PipelineHealthAnalyzer.TAG_END)
        assertThat(ended.single().tags).contains(PipelineHealthAnalyzer.DURATION_TAG + 30)
    }

    @Test
    fun `steady frames keep the logs alive and a silent stream report raises the blind spot at once`() {
        assertThat(run(listOf(bridge(T)) + frames(T + 10, T + 600), endS = T + 610).findings).isEmpty()
        val silent = run(
            listOf(
                bridge(T),
                frame(T + 1),
                health(T + 2, PipelineHealth.Component.COMPONENT_DIAG_STREAM, PipelineHealth.State.STATE_SILENT),
            ),
        ).findings
        assertThat(silent.map { it.reason }).containsExactly(PipelineHealthAnalyzer.DIAG_SILENT)
        val back = run(
            listOf(
                bridge(T),
                health(T + 2, PipelineHealth.Component.COMPONENT_DIAG_STREAM, PipelineHealth.State.STATE_SILENT),
            ) +
                health(T + 5, PipelineHealth.Component.COMPONENT_DIAG_STREAM, PipelineHealth.State.STATE_OK),
        ).findings
        assertThat(back.map { it.phase() })
            .containsExactly(PipelineHealthAnalyzer.TAG_START, PipelineHealthAnalyzer.TAG_END)
            .inOrder()
        // Modem-log NAS lines count as frames; framework lines do not.
        assertThat(
            run(listOf(bridge(T)) + (1..20).map { nas(T + it * 20L) }, endS = T + 410).findings.map { it.reason },
        )
            .doesNotContain(PipelineHealthAnalyzer.DIAG_SILENT)
        assertThat(
            run(listOf(bridge(T)) + (1..20).map { nas(T + it * 20L, source = Source.SOURCE_FW) }, endS = T + 410)
                .findings.map { it.reason },
        )
            .contains(PipelineHealthAnalyzer.DIAG_SILENT)
    }

    @Test
    fun `registered on NR with no NAS event for five minutes raises no_nas_5min and the next NAS event clears it`() {
        // The last modem log event is the NAS event at T + 2: five minutes later the gap starts.
        val events = listOf(bridge(T), reg(T + 1), nas(T + 2))
        assertThat(run(events, endS = T + 301).findings.noNas()).isEmpty()
        assertThat(run(events, endS = T + 302).findings.noNas()).containsExactly(PipelineHealthAnalyzer.TAG_START)
        val cleared = run(events + nas(T + 400)).findings
        assertThat(cleared.noNas())
            .containsExactly(PipelineHealthAnalyzer.TAG_START, PipelineHealthAnalyzer.TAG_END)
            .inOrder()
        // A NAS event of any confidence, also an identity request, clears it.
        val identity = base(T + 400, confidence = Confidence.CONFIDENCE_LOW)
            .copy(identity_requested = IdentityRequested())
        assertThat(run(events + identity).findings.noNas().last()).isEqualTo(PipelineHealthAnalyzer.TAG_END)
        // Another modem log event (a cell report) clears it as well: the stream is alive.
        assertThat(run(events + cellEvent(T + 400)).findings.noNas().last()).isEqualTo(PipelineHealthAnalyzer.TAG_END)
    }

    @Test
    fun `an idle phone with modem log events but no NAS gives no record`() {
        // A cell report every 40 seconds for ten minutes, a metadata frame in between, no NAS event.
        val idle = listOf(bridge(T), reg(T + 1)) +
            (1..15).map { cellEvent(T + it * 40L) } +
            (1..14).map { frame(T + it * 40L + 20L) }
        val sorted = idle.sortedBy { it.ts_elapsed_ns }
        assertThat(run(sorted, endS = T + 620).findings).isEmpty()
        // Every modem log source and a decoder report with frames count; framework and QMI events do not.
        val counted = listOf(
            cellEvent(T + 30, Source.SOURCE_OTA),
            cellEvent(T + 30, Source.SOURCE_META),
            base(T + 30, source = Source.SOURCE_BRIDGE).copy(decoder_stats = DecoderStats(f3_total = 3)),
            base(T + 30, source = Source.SOURCE_BRIDGE).copy(decoder_stats = DecoderStats(meta_total = 3)),
        )
        for (event in counted) {
            assertThat(run(listOf(bridge(T), event, cellEvent(T + 80)), endS = T + 89).findings).isEmpty()
        }
        val notCounted = listOf(
            cellEvent(T + 30, Source.SOURCE_FW),
            cellEvent(T + 30, Source.SOURCE_QMI),
            base(T + 30, source = Source.SOURCE_BRIDGE).copy(decoder_stats = DecoderStats()),
        )
        for (event in notCounted) {
            assertThat(run(listOf(bridge(T), event), endS = T + 61).findings.map { it.reason })
                .containsExactly(PipelineHealthAnalyzer.DIAG_SILENT)
        }
    }

    @Test
    fun `a stream that really stops raises silent logs and no_nas_5min and the next frame clears both`() {
        val events = listOf(bridge(T), reg(T + 1), frame(T + 2), frame(T + 22))
        val found = run(events + frame(T + 400)).findings
        assertThat(found.map { it.reason to it.phase() }).containsExactly(
            PipelineHealthAnalyzer.DIAG_SILENT to PipelineHealthAnalyzer.TAG_START,
            PipelineHealthAnalyzer.NO_NAS_5MIN to PipelineHealthAnalyzer.TAG_START,
            PipelineHealthAnalyzer.DIAG_SILENT to PipelineHealthAnalyzer.TAG_END,
            PipelineHealthAnalyzer.NO_NAS_5MIN to PipelineHealthAnalyzer.TAG_END,
        ).inOrder()
    }

    @Test
    fun `airplane mode or radio off suppresses no_nas_5min and ends an open one`() {
        val events = listOf(bridge(T), reg(T + 1), nas(T + 2), airplane(T + 100, true))
        assertThat(run(events, endS = T + 900).findings.noNas()).isEmpty()
        val open = run(listOf(bridge(T), reg(T + 1), nas(T + 2), airplane(T + 350, true))).findings
        assertThat(open.noNas())
            .containsExactly(PipelineHealthAnalyzer.TAG_START, PipelineHealthAnalyzer.TAG_END).inOrder()
        // The timer starts again when the radio comes back.
        val back = listOf(
            bridge(T),
            reg(T + 1),
            nas(T + 2),
            airplane(T + 100, true),
            airplane(T + 500, false),
        )
        assertThat(run(back, endS = T + 799).findings.noNas()).isEmpty()
        assertThat(run(back, endS = T + 800).findings.noNas()).containsExactly(PipelineHealthAnalyzer.TAG_START)
    }

    @Test
    fun `no NAS source, no registration or another SIM's NAS events give no_nas_5min its usual meaning`() {
        // No bridge, no frames, no NAS event ever: T4 and T5 have no NAS source.
        assertThat(run(listOf(reg(T + 1)), endS = T + 1_000).findings).isEmpty()
        // Not registered.
        val searching = listOf(bridge(T), reg(T + 1, RegistrationState.State.STATE_SEARCHING)) + frames(T + 2, T + 400)
        assertThat(run(searching).findings.map { it.reason }).doesNotContain(PipelineHealthAnalyzer.NO_NAS_5MIN)
        // A NAS event of the other SIM is a modem log frame: the stream is alive, so it ends the gap.
        val alone = listOf(bridge(T), reg(T + 1), nas(T + 2))
        assertThat(run(alone, endS = T + 400).findings.noNas()).containsExactly(PipelineHealthAnalyzer.TAG_START)
        val other = alone + nas(T + 299, sim = 1)
        assertThat(run(other, endS = T + 400).findings.noNas()).isEmpty()
    }

    @Test
    fun `bridge, mask and hook reports raise their states, an unset state is no report`() {
        val down = run(listOf(bridge(T, PipelineHealth.State.STATE_DOWN))).findings
        assertThat(down.map { it.reason }).containsExactly(PipelineHealthAnalyzer.BRIDGE_DOWN)
        // An unset producer state shows no gap, alone or after a known state.
        assertThat(run(listOf(bridge(T, PipelineHealth.State.STATE_UNSPECIFIED))).findings).isEmpty()
        val upThenUnset = run(listOf(bridge(T), frame(T + 1), bridge(T + 2, PipelineHealth.State.STATE_UNSPECIFIED), frame(T + 3)))
        assertThat(upThenUnset.findings).isEmpty()
        // An unset report does not end a known fault either: the last known state stays.
        val downThenUnset = run(listOf(bridge(T, PipelineHealth.State.STATE_DOWN), bridge(T + 2, PipelineHealth.State.STATE_UNSPECIFIED)))
        assertThat(downThenUnset.findings.map { it.phase() }).containsExactly(PipelineHealthAnalyzer.TAG_START)
        val diag = PipelineHealth.Component.COMPONENT_DIAG_STREAM
        assertThat(run(listOf(bridge(T), frame(T + 1), health(T + 2, diag, PipelineHealth.State.STATE_UNSPECIFIED), frame(T + 3))).findings)
            .isEmpty()
        val upAgain = run(listOf(bridge(T, PipelineHealth.State.STATE_LOST), bridge(T + 5), frame(T + 6))).findings
        assertThat(upAgain.map { it.phase() })
            .containsExactly(PipelineHealthAnalyzer.TAG_START, PipelineHealthAnalyzer.TAG_END)
            .inOrder()

        // The log mask part (applied, or no mask handed to a logger) is not a problem state.
        val mask = PipelineHealth.Component.COMPONENT_LOG_MASK
        for (state in listOf(
            PipelineHealth.State.STATE_OK,
            PipelineHealth.State.STATE_DISABLED,
            PipelineHealth.State.STATE_LOST,
            PipelineHealth.State.STATE_UNSPECIFIED,
        )) {
            assertThat(run(listOf(health(T, mask, state))).findings).isEmpty()
        }

        val hook = PipelineHealth.Component.COMPONENT_HOOK
        assertThat(run(listOf(health(T, hook, PipelineHealth.State.STATE_SILENT))).findings.map { it.reason })
            .containsExactly(PipelineHealthAnalyzer.LSPOSED_NOT_LOADED)
        assertThat(run(listOf(health(T, hook, PipelineHealth.State.STATE_UNSPECIFIED))).findings).isEmpty()
        // Disabled means not installed: no gap.
        assertThat(run(listOf(health(T, hook, PipelineHealth.State.STATE_DISABLED))).findings).isEmpty()
        // No report at all raises nothing.
        assertThat(run(listOf(frame(T)), endS = T + 1_000).findings).isEmpty()
    }

    @Test
    fun `device-wide states are reported on the lane of the lowest SIM slot only`() {
        val second = ctx.copy(
            sim = SimSlot(1),
            otherSim = SimContextSummary(SimSlot(0), null, null, null, null, null, roaming = false),
        )
        assertThat(run(listOf(bridge(T, PipelineHealth.State.STATE_DOWN)), context = second).findings).isEmpty()
        val first = ctx.copy(otherSim = SimContextSummary(SimSlot(1), null, null, null, null, null, roaming = false))
        assertThat(run(listOf(bridge(T, PipelineHealth.State.STATE_DOWN)), context = first).findings).hasSize(1)
    }

    @Test
    fun `a monitoring gap that ended gives one closed record, an open gap gives none`() {
        val gap = base(T + 31, sim = -1, source = Source.SOURCE_BRIDGE).copy(
            monitoring_gap = MonitoringGap(
                start_elapsed_ns = T * SECOND,
                end_elapsed_ns = (T + 30) * SECOND,
                reason = MonitoringGap.Reason.REASON_RING_OVERFLOW,
            ),
        )
        val found = run(listOf(gap)).findings.single()
        assertThat(found.reason).isEqualTo(PipelineHealthAnalyzer.DIAG_SILENT)
        assertThat(found.tags).containsAtLeast(
            PipelineHealthAnalyzer.TAG_CLOSED,
            PipelineHealthAnalyzer.DURATION_TAG + 30,
        )
        val boot = gap.copy(monitoring_gap = gap.monitoring_gap!!.copy(reason = MonitoringGap.Reason.REASON_BOOT_GAP))
        assertThat(run(listOf(boot)).findings.single().reason).isEqualTo(PipelineHealthAnalyzer.DIAG_SILENT)
        val open = gap.copy(monitoring_gap = MonitoringGap(start_elapsed_ns = T * SECOND, end_elapsed_ns = 0))
        assertThat(run(listOf(open)).findings).isEmpty()
    }

    @Test
    fun `a clock that goes back starts over and the state round-trips`() {
        val before = run(listOf(bridge(T, PipelineHealth.State.STATE_DOWN))).state
        assertThat(PipelineHealthState.decode(before).open).hasSize(1)
        val after = PipelineHealthState.decode(run(listOf(frame(5)), start = before).state)
        assertThat(after.open).isEmpty()
        assertThat(after.bridge).isEqualTo(BridgeKnown.NOT_REPORTED)

        val mid = run(listOf(bridge(T), reg(T + 1), nas(T + 2), airplane(T + 3, true))).state
        val decoded = PipelineHealthState.decode(mid)
        assertThat(decoded.encode()).isEqualTo(mid)
        for (bytes in listOf(ByteArray(0), byteArrayOf(3), mid.copyOf(mid.size - 1), mid + 0)) {
            assertThat(PipelineHealthState.decode(bytes)).isEqualTo(PipelineHealthState())
            analyzer.onEvent(frame(T), ctx, bytes, T * SECOND)
            analyzer.onTick(ctx, bytes, T * SECOND)
        }
        assertThat(analyzer.onEvent(frame(-1), ctx, mid, 0).state).isEqualTo(mid)
        assertThat(analyzer.onTick(ctx, analyzer.initialState(), SECOND).state).isEqualTo(analyzer.initialState())
    }

    @Test
    fun `the deadline is the end of the earliest silence window`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(3), 0L)).isNull()

        val start = T * SECOND
        val up = PipelineHealthState(bridge = BridgeKnown.UP, bridgeUpSinceNs = start, lastEventNs = start).encode()
        val diagDue = start + PipelineHealthAnalyzer.DIAG_SILENT_NS
        assertThat(analyzer.nextDeadlineNs(up, start)).isEqualTo(diagDue)
        assertThat(analyzer.onTick(ctx, up, diagDue - 1L).findings).isEmpty()
        assertThat(analyzer.onTick(ctx, up, diagDue).findings).isNotEmpty()

        val registered = PipelineHealthState(
            registered = true,
            registeredSinceNs = start,
            lastFrameNs = start,
            lastEventNs = start,
        ).encode()
        val nasDue = start + PipelineHealthAnalyzer.NO_NAS_NS
        assertThat(analyzer.nextDeadlineNs(registered, start)).isEqualTo(nasDue)
        assertThat(analyzer.onTick(ctx, registered, nasDue - 1L).findings).isEmpty()
        assertThat(analyzer.onTick(ctx, registered, nasDue).findings).isNotEmpty()

        val opened = analyzer.onTick(ctx, registered, nasDue).state
        assertThat(analyzer.nextDeadlineNs(opened, nasDue)).isNull()
    }

    @Test
    fun `the other SIM lane keeps the NAS silence deadline and leaves out the modem log silence`() {
        val start = T * SECOND
        val state = PipelineHealthState(
            bridge = BridgeKnown.UP,
            bridgeUpSinceNs = start,
            registered = true,
            registeredSinceNs = start,
            lastFrameNs = start,
            lastEventNs = start,
        ).encode()
        val diagDue = start + PipelineHealthAnalyzer.DIAG_SILENT_NS
        val nasDue = start + PipelineHealthAnalyzer.NO_NAS_NS
        val first = ctx.copy(otherSim = SimContextSummary(SimSlot(1), null, null, null, null, null, roaming = false))
        val second = ctx.copy(
            sim = SimSlot(1),
            otherSim = SimContextSummary(SimSlot(0), null, null, null, null, null, roaming = false),
        )

        assertThat(analyzer.nextDeadlineNs(first, state, start)).isEqualTo(diagDue)
        // The tick at the modem log deadline does nothing on the other lane, so that deadline must not be asked for.
        assertThat(analyzer.onTick(second, state, diagDue).findings.map { it.reason })
            .doesNotContain(PipelineHealthAnalyzer.DIAG_SILENT)
        assertThat(analyzer.nextDeadlineNs(second, state, start)).isEqualTo(nasDue)
    }

    @Test
    fun `the code descriptor matches the asset, never raises a verdict`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(AnalyzerDescriptorYaml.decode(PipelineHealthDescriptor.YAML)).isEqualTo(asset)
        assertThat(analyzer.meta.requires).isEqualTo(asset.requires.all.toSet())
        assertThat(asset.signals.map { it.key }).containsExactlyElementsIn(PipelineHealthAnalyzer.REASONS)
        assertThat(asset.signals.map { it.resolvedClass }.toSet()).containsExactly(SignalClass.CORROBORATION)
        assertThat(asset.gates).isEmpty()
    }

    @Test
    fun `a missing required capability blocks the analyzer and names its reason`() {
        val compiled = BundledAnalyzers.compile(STEM, mapOf(PipelineHealthAnalyzer.ID to analyzer))
        checkUnavailableStates(compiled, PipelineHealthAnalyzer.ID)
    }

    @Test
    fun `every fixture replays through the real lane with its expected findings`() {
        val compiled = BundledAnalyzers.compile(STEM, mapOf(PipelineHealthAnalyzer.ID to analyzer))
        val names = AnalyzerFixtures.dir(PipelineHealthAnalyzer.ID).toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "bridge_up_no_frames",
            "no_nas_then_nas",
            "airplane_suppresses_no_nas",
            "near_silent_capture",
            "closed_bridge_gap",
            "idle_phone_normal_day",
            "stream_stops",
        )
        for (name in names) {
            val result = replayFixture(compiled, PipelineHealthAnalyzer.ID, name)
            for (finding in result.findings) assertWithMessage(name)
                .that(finding.signalClass)
                .isEqualTo(SignalClass.CORROBORATION)
        }
    }

    private companion object {
        const val STEM = "pipeline-health"
        const val SECOND = 1_000_000_000L
        const val T = 20_000L
    }
}
