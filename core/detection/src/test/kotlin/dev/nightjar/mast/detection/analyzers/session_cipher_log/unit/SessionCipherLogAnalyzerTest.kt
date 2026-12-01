package dev.nightjar.mast.detection.analyzers.session_cipher_log.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.detection.analyzers.session_cipher_log.SessionCipherLogAnalyzer
import dev.nightjar.mast.detection.analyzers.session_cipher_log.SessionCipherLogState
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replayFixture
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import org.junit.Test
import java.io.File

class SessionCipherLogAnalyzerTest {
    private val analyzer = SessionCipherLogAnalyzer()
    private val compiled by lazy {
        BundledAnalyzers.compile("session-cipher-log", mapOf(SessionCipherLogAnalyzer.ID to analyzer))
    }
    private var seq = 0L

    private fun run(events: List<NormalizedEvent>, ctx: SimContext = replaySimContext()): List<Finding> {
        var state = analyzer.initialState()
        val findings = mutableListOf<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun base(dayOffset: Long = 0L): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = seq * 1_000_000_000L,
            ts_wall_ms = WALL_START + dayOffset * DAY_MS + seq * 1_000L,
            sim = 0,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = "qualcomm",
        )
    }

    private fun smc(
        enc: CipherAlg = CipherAlg.CIPHER_ALG_UNSPECIFIED,
        integrity: IntegrityAlg = IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED,
        net: NetType = NetType.NET_TYPE_LTE,
        layer: Layer = Layer.LAYER_AS,
        anomaly: SecurityModeObserved.Anomaly = SecurityModeObserved.Anomaly.ANOMALY_UNSPECIFIED,
        accepted: Boolean = true,
        on: Boolean? = null,
        day: Long = 0L,
    ) = base(day).copy(
        security_mode_observed = SecurityModeObserved(
            layer = layer,
            net_type = net,
            enc_alg = enc,
            int_alg = integrity,
            anomaly = anomaly,
            accepted = accepted,
            ciphering_on = on,
        ),
    )

    private fun cell(key: CellKey) = base().copy(cell_observed = CellObserved(cell = key, serving = true))

    @Test
    fun `no state has a time deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(5, 5, 5), 0L)).isNull()
    }

    @Test
    fun `every fixture replays to its expected findings through the SIM lane`() {
        val names = AnalyzerFixtures.dir("session_cipher_log").toFile().list().orEmpty()
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
            .sorted()
        assertThat(names).containsAtLeast(
            "lte_eea2_logged",
            "eia0_refused_benign",
            "gsm_sc_zero",
            "weaker_after_eea2",
            "weaker_after_window",
            "null_in_emergency",
            "plaintext_nea0",
            "hal3_nea0",
            "nr_sa_not_reported",
            "gsm_on_off",
            "low_confidence",
        )
        for (name in names) replayFixture(compiled, "session_cipher_log", name)
    }

    @Test
    fun `the LTE AS session records EEA2 and EIA2 on the AS layer`() {
        val finding = run(listOf(smc(CipherAlg.CIPHER_ALG_EEA2, IntegrityAlg.INTEGRITY_ALG_EIA2))).single()

        assertThat(finding.reason).isEqualTo(SessionCipherLogAnalyzer.REASON_SESSION)
        assertThat(finding.incidentType).isEqualTo(IncidentType.INFO_ONLY)
        assertThat(finding.formatArgs).containsExactly(
            FindingFormatArg.Token("AS"),
            FindingFormatArg.NetworkType(NetType.NET_TYPE_LTE),
            FindingFormatArg.Token("EEA2"),
            FindingFormatArg.Token("EIA2"),
        ).inOrder()
    }

    @Test
    fun `the refusal lines of null security give nothing`() {
        val refused = smc(
            CipherAlg.CIPHER_ALG_EEA2,
            IntegrityAlg.INTEGRITY_ALG_EIA2,
            anomaly = SecurityModeObserved.Anomaly.ANOMALY_EIA0_REJECTED,
            accepted = false,
        )
        // Even a decoder that wrongly sets EIA0 on a refusal line gives no null finding.
        val wronglyDecoded = smc(
            integrity = IntegrityAlg.INTEGRITY_ALG_EIA0,
            anomaly = SecurityModeObserved.Anomaly.ANOMALY_EIA0_REJECTED,
            accepted = false,
        )

        assertThat(run(listOf(refused, wronglyDecoded))).isEmpty()
    }

    @Test
    fun `null algorithms and null markers give only an information record`() {
        val nulls = run(
            listOf(
                smc(CipherAlg.CIPHER_ALG_EEA0),
                smc(CipherAlg.CIPHER_ALG_NEA0, net = NetType.NET_TYPE_NR_SA),
                smc(CipherAlg.CIPHER_ALG_A5_0, net = NetType.NET_TYPE_GSM),
                smc(CipherAlg.CIPHER_ALG_A5_2, net = NetType.NET_TYPE_GSM),
                smc(integrity = IntegrityAlg.INTEGRITY_ALG_NIA0, net = NetType.NET_TYPE_NR_SA),
                smc(anomaly = SecurityModeObserved.Anomaly.ANOMALY_INSECURE_A5_2, accepted = false),
            ),
        )

        assertThat(nulls.map { it.reason }.toSet()).containsExactly(SessionCipherLogAnalyzer.REASON_SESSION)
        for (finding in nulls) {
            assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
            assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
            assertThat(finding.incidentType).isEqualTo(IncidentType.INFO_ONLY)
        }
        assertThat(nulls).hasSize(6)
    }

    @Test
    fun `a weaker cipher on the same PLMN and network type is logged as a plain record`() {
        val weaker = run(listOf(smc(CipherAlg.CIPHER_ALG_EEA2), smc(CipherAlg.CIPHER_ALG_EEA1, day = 10)))

        assertThat(weaker.map { it.reason }.toSet()).containsExactly(SessionCipherLogAnalyzer.REASON_SESSION)
        assertThat(weaker).hasSize(2)
        assertThat(weaker.all { it.rawSeverity == RawSeverity.INFO }).isTrue()
    }

    @Test
    fun `the history is per PLMN and an unknown PLMN or wall time is never compared`() {
        val lteCell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
        val foreign = lteCell.copy(mnc = "02")
        val otherPlmn = run(
            listOf(cell(lteCell), smc(CipherAlg.CIPHER_ALG_EEA2), cell(foreign), smc(CipherAlg.CIPHER_ALG_EEA1)),
        )
        val noPlmn = run(
            listOf(smc(CipherAlg.CIPHER_ALG_EEA2), smc(CipherAlg.CIPHER_ALG_EEA1)),
            replaySimContext().copy(servingPlmn = null),
        )
        val noWall = run(
            listOf(
                smc(CipherAlg.CIPHER_ALG_EEA2).copy(ts_wall_ms = 0L),
                smc(CipherAlg.CIPHER_ALG_EEA1).copy(ts_wall_ms = 0L),
            ),
        )

        for (list in listOf(otherPlmn, noPlmn, noWall)) {
            assertThat(list.map { it.reason }.toSet()).containsExactly(SessionCipherLogAnalyzer.REASON_SESSION)
        }
    }

    @Test
    fun `a null session never becomes the best value`() {
        val findings = run(listOf(smc(CipherAlg.CIPHER_ALG_EEA0), smc(CipherAlg.CIPHER_ALG_EEA1)))

        assertThat(findings.map { it.reason }.toSet()).containsExactly(SessionCipherLogAnalyzer.REASON_SESSION)
        assertThat(findings).hasSize(2)
    }

    @Test
    fun `an NR SA command with no algorithm is logged as not reported`() {
        val finding = run(listOf(smc(net = NetType.NET_TYPE_NR_SA))).single()

        assertThat(finding.reason).isEqualTo(SessionCipherLogAnalyzer.REASON_SESSION)
        assertThat(finding.formatArgs.drop(2)).containsExactly(
            FindingFormatArg.Token(SessionCipherLogAnalyzer.NOT_REPORTED),
            FindingFormatArg.Token(SessionCipherLogAnalyzer.NOT_REPORTED),
        ).inOrder()
        // The detail shows the degraded text: this phone does not report the 5G algorithm.
        assertThat(analyzer.descriptor.unavailable.map { it.reason.value })
            .contains("@string/session_cipher_log_na_5g_alg")
    }

    @Test
    fun `2G on and off states are logged and a line with no state gives nothing`() {
        val gsm = run(
            listOf(
                smc(net = NetType.NET_TYPE_GSM, layer = Layer.LAYER_GSM_RR, accepted = false, on = true),
                smc(net = NetType.NET_TYPE_GSM, layer = Layer.LAYER_GSM_RR, accepted = false, on = false),
                smc(net = NetType.NET_TYPE_GSM, layer = Layer.LAYER_GSM_RR, accepted = false),
            ),
        )

        assertThat(gsm.map { it.formatArgs[2] })
            .containsExactly(FindingFormatArg.Token("on"), FindingFormatArg.Token("off"))
            .inOrder()
    }

    @Test
    fun `the record is quiet during an emergency call and has no gates`() {
        val descriptor = analyzer.descriptor

        assertThat(descriptor.signals.map { it.key }).containsExactly(SessionCipherLogAnalyzer.REASON_SESSION)
        assertThat(descriptor.gatesFor(SessionCipherLogAnalyzer.REASON_SESSION)).isEmpty()
        assertThat(descriptor.quietDuringEmergencyCallFor(SessionCipherLogAnalyzer.REASON_SESSION)).isTrue()
        // The emergency fixture makes no record: the reason is quiet during an emergency call.
        val result = replayFixture(compiled, "session_cipher_log", "null_in_emergency")
        assertThat(result.findings).isEmpty()
    }

    @Test
    fun `EEA1, EEA2 and EEA3 rank equal, so the newest of them is the best value`() {
        fun bestAfter(vararg events: NormalizedEvent): SessionCipherLogState {
            var state = analyzer.initialState()
            for (e in events) state = analyzer.onEvent(e, replaySimContext(), state, e.ts_elapsed_ns).state
            return SessionCipherLogState.decode(state)
        }
        val eea1 = bestAfter(smc(CipherAlg.CIPHER_ALG_EEA2), smc(CipherAlg.CIPHER_ALG_EEA1)).best.single()
        assertThat(eea1.alg).isEqualTo(CipherAlg.CIPHER_ALG_EEA1.value)
        val eea3 = bestAfter(smc(CipherAlg.CIPHER_ALG_EEA1), smc(CipherAlg.CIPHER_ALG_EEA3)).best.single()
        assertThat(eea3.alg).isEqualTo(CipherAlg.CIPHER_ALG_EEA3.value)
        assertThat(eea1.rank).isEqualTo(eea3.rank)
        val nea1 = bestAfter(
            smc(CipherAlg.CIPHER_ALG_NEA2, net = NetType.NET_TYPE_NR_SA),
            smc(CipherAlg.CIPHER_ALG_NEA1, net = NetType.NET_TYPE_NR_SA),
        ).best.single()
        assertThat(nea1.alg).isEqualTo(CipherAlg.CIPHER_ALG_NEA1.value)
        // A5/1 still ranks below A5/3 in 2G: the best value stays A5/3.
        val gsm = bestAfter(
            smc(CipherAlg.CIPHER_ALG_A5_3, net = NetType.NET_TYPE_GSM),
            smc(CipherAlg.CIPHER_ALG_A5_1, net = NetType.NET_TYPE_GSM),
        ).best.single()
        assertThat(gsm.alg).isEqualTo(CipherAlg.CIPHER_ALG_A5_3.value)
    }

    @Test
    fun `the state round-trips and a broken state starts over`() {
        val events = listOf(
            smc(CipherAlg.CIPHER_ALG_EEA2),
            smc(CipherAlg.CIPHER_ALG_NEA2, net = NetType.NET_TYPE_NR_SA),
        )
        var state = analyzer.initialState()
        for (e in events) state = analyzer.onEvent(e, replaySimContext(), state, e.ts_elapsed_ns).state

        val decoded = SessionCipherLogState.decode(state)
        assertThat(decoded.best.map { it.key }).containsExactly("001-01/LTE", "001-01/NR_SA").inOrder()
        assertThat(decoded.encode()).isEqualTo(state)
        assertThat(SessionCipherLogState.decode(byteArrayOf(1, 2)))
            .isEqualTo(SessionCipherLogState())
        assertThat(analyzer.onTick(replaySimContext(), state, 0L).state).isEqualTo(state)
    }

    @Test
    fun `the descriptor copy matches the asset`() {
        val asset = File("src/main/assets/analyzers/session-cipher-log.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(SessionCipherLogAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun `missing capabilities block the analyzer and every reason string exists`() {
        val descriptor = analyzer.descriptor
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "unsupported", null, AvailabilityConfidence.PROBED)
        val caps = descriptor.requires.ids.associateWith { missing }

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val strings = File("src/main/res/values/strings_session_cipher_log.xml").readText()
        val refs = descriptor.unavailable.map { it.reason.value } +
            descriptor.reasonStrings.values.flatMap { listOf(it.title.value, it.summary.value) } +
            listOf("@string/session_cipher_log_na_t2only", "@string/session_cipher_log_reason_null_marker")
        for (ref in refs) {
            val name = ref.removePrefix("@string/")
            assertWithMessage(name).that(strings).contains("name=\"$name\"")
        }
    }

    private companion object {
        const val DAY_MS: Long = 24L * 3_600L * 1_000L
        const val WALL_START: Long = 1_795_200_000_000L
    }
}
