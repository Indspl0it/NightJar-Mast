package dev.nightjar.mast.detection.analyzers.modem_client_audit.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.modem_client_audit.ModemClientAuditAnalyzer
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.analyzers.support.unavailableReason
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.ModemClientSeen.Channel
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

/** Unit tests of the modem client audit analyzer. Synthetic UIDs and example package names only. */
class ModemClientAuditAnalyzerTest {
    private val analyzer = ModemClientAuditAnalyzer()
    private val ctx = replaySimContext()
    private var seq = 0L

    private fun seen(
        atSeconds: Long,
        channel: Channel = Channel.CHANNEL_AF_QIPCRTR,
        uid: Int = 10_234,
        process: String = "com.example.x",
        pid: Int = 4_321,
        allowListed: Boolean = false,
        sim: Int = DEVICE,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atSeconds * SECOND,
        ts_wall_ms = BASE_WALL_MS + atSeconds * 1_000L,
        sim = sim,
        confidence = confidence,
        modem_client_seen = ModemClientSeen(
            pid = pid,
            uid = uid,
            process_name = process,
            channel = channel,
            allow_listed = allowListed,
        ),
    )

    private fun run(vararg events: NormalizedEvent, context: SimContext = ctx): List<Finding> {
        var state = analyzer.initialState()
        val out = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            out += step.findings
        }
        return out
    }

    @Test
    fun `no state has a deadline because the tick does no work`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
        val reported = analyzer.onEvent(seen(0), ctx, analyzer.initialState(), 0L).state
        assertThat(analyzer.nextDeadlineNs(reported, 0L)).isNull()
        assertThat(analyzer.onTick(ctx, reported, 10 * ModemClientAuditAnalyzer.REPEAT_NS).state).isEqualTo(reported)
    }

    @Test
    fun `the descriptor copy matches the asset`() {
        assertThat(analyzer.descriptor)
            .isEqualTo(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text("modem-client-audit")))
    }

    @Test
    fun `an app UID with a QRTR socket makes the strong client reason with its process`() {
        val finding = run(seen(0)).single()

        assertThat(finding.reason).isEqualTo(ModemClientAuditAnalyzer.REASON_CLIENT)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.DEVICE_INTEGRITY)
        assertThat(finding.tags)
            .containsExactly("uid:10234", "process:com.example.x", "pid:4321", "channel:af_qipcrtr")
        assertThat(finding.evidenceSeqs).containsExactly(1L)
    }

    @Test
    fun `DIAG, QMI and OEM hook channels also make the client reason`() {
        for (channel in listOf(Channel.CHANNEL_DIAG_NODE, Channel.CHANNEL_QMI_NODE, Channel.CHANNEL_OEM_HOOK)) {
            assertWithMessage(channel.name).that(run(seen(0, channel)).single().reason)
                .isEqualTo(ModemClientAuditAnalyzer.REASON_CLIENT)
        }
    }

    @Test
    fun `only allow-listed clients make nothing`() {
        val clean = run(
            seen(0, uid = 0, process = "/vendor/bin/qrtr-ns", allowListed = true),
            seen(1, uid = 1000, process = "/vendor/bin/qcrild", allowListed = true),
            seen(2, uid = 0, process = "/data/adb/nightjar-mast/bridge", allowListed = true),
        )
        assertThat(clean).isEmpty()
    }

    @Test
    fun `a RIL vendor command for an unknown caller makes the strong RIL reason`() {
        val finding = run(seen(0, Channel.CHANNEL_RIL_VENDOR_CMD, pid = 0)).single()

        assertThat(finding.reason).isEqualTo(ModemClientAuditAnalyzer.REASON_RIL)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.tags).containsExactly("uid:10234", "process:com.example.x", "channel:ril_vendor_cmd")
    }

    @Test
    fun `an unspecified channel, low confidence and an empty record make nothing`() {
        assertThat(run(seen(0, Channel.CHANNEL_UNSPECIFIED))).isEmpty()
        assertThat(run(seen(0, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
        assertThat(run(seen(0, confidence = Confidence.CONFIDENCE_UNSPECIFIED))).isEmpty()
        assertThat(run(seen(0, process = " ", pid = 0))).isEmpty()
    }

    @Test
    fun `a process with no name but a PID is still reported`() {
        assertThat(run(seen(0, process = "")).single().tags)
            .containsExactly("uid:10234", "pid:4321", "channel:af_qipcrtr")
    }

    @Test
    fun `the same client gives one finding in 24 hours and is reported again after that`() {
        val findings = run(seen(0), seen(600), seen(DAY - 1), seen(DAY))

        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 4L).inOrder()
    }

    @Test
    fun `the client and RIL reasons of one app are separate, and so are two apps`() {
        val findings = run(
            seen(0),
            seen(1, Channel.CHANNEL_RIL_VENDOR_CMD),
            seen(2, uid = 10_301, process = "com.example.y"),
            seen(3, Channel.CHANNEL_DIAG_NODE),
        )
        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 2L, 3L).inOrder()
    }

    @Test
    fun `after a reboot the elapsed clock starts again and the client is reported again`() {
        assertThat(run(seen(5_000), seen(10))).hasSize(2)
    }

    @Test
    fun `a full table drops the oldest client first`() {
        val max = ModemClientAuditAnalyzer.MAX_CLIENTS
        val first = (0 until max).map { seen(it.toLong(), uid = 20_000 + it, process = "p$it") }
        val newer = seen(max.toLong(), uid = 30_000, process = "new")
        // The first client left the table when the newer one came, so it is reported again.
        val again = seen(max.toLong() + 1, uid = 20_000, process = "p0")
        // That pushed out the second client, but the third one is still in the table.
        val stillKnown = seen(max.toLong() + 2, uid = 20_002, process = "p2")

        val findings = run(*(first + newer + again + stillKnown).toTypedArray())

        assertThat(findings).hasSize(max + 2)
    }

    @Test
    fun `a device event is recorded only in the lane of the lowest SIM`() {
        val second = replaySimContext(SimSlot(1)).copy(
            otherSim = SimContextSummary(SimSlot(0), null, null, null, null, null, roaming = false),
        )
        assertThat(run(seen(0), context = second)).isEmpty()
        assertThat(run(seen(0), context = ctx)).hasSize(1)
        assertThat(run(seen(0, sim = 1), context = ctx)).isEmpty()
    }

    @Test
    fun `without LSPosed the scan part runs and the degraded state shows the LSPosed text`() {
        val compiled = BundledAnalyzers.compile("modem-client-audit", mapOf(ModemClientAuditAnalyzer.ID to analyzer))
        val descriptor = compiled.descriptor
        val inputs = activationInputs(descriptor, mapOf("obs.audit.ril_callers" to AvailabilityStatus.NEEDS_INSTALL))

        assertThat(ActivationPlanner.evaluate(listOf(compiled), inputs).activeIds).containsExactly(descriptor.id)
        assertThat(unavailableReason(descriptor, AvailabilityStatus.DEGRADED)?.resourceName)
            .isEqualTo("modem_client_audit_na_lsposed")
    }

    @Test
    fun `with neither source the analyzer does not run and every state has its text`() {
        val compiled = BundledAnalyzers.compile("modem-client-audit", mapOf(ModemClientAuditAnalyzer.ID to analyzer))
        val descriptor = compiled.descriptor
        val none = mapOf(
            "obs.audit.modem_clients" to AvailabilityStatus.UNAVAILABLE,
            "obs.audit.ril_callers" to AvailabilityStatus.NEEDS_INSTALL,
        )

        assertThat(ActivationPlanner.evaluate(listOf(compiled), activationInputs(descriptor, none)).activeIds).isEmpty()
        val strings = BundledAnalyzers.stringNames(ModemClientAuditAnalyzer.ID)
        for (reason in descriptor.unavailable) assertThat(strings).contains(reason.resourceName)
    }

    private companion object {
        const val DEVICE = -1
        const val SECOND = 1_000_000_000L
        const val DAY = 24L * 3_600L
        const val BASE_WALL_MS = 1_795_211_000_000L
    }
}
