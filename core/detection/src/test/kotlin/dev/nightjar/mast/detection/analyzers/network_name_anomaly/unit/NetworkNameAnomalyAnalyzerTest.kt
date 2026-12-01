package dev.nightjar.mast.detection.analyzers.network_name_anomaly.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer.Companion.displayToken
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer.Companion.hasBadCharacters
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer.Companion.malformedLength
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyState
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic data only: test network 001-01, made-up cell IDs, made-up operator names. The India
// cases use the country code 404 with a made-up network code and cell, and no location. The odd
// network time cases are in the time-jump analyzer tests.

class NetworkNameAnomalyAnalyzerTest {
    private val analyzer = NetworkNameAnomalyAnalyzer()
    private var seq = 0L
    private var state = analyzer.initialState()

    private fun envelope(s: Long, source: Source, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = s * NS,
            sim = 0,
            source = source,
            confidence = confidence,
            backend = if (source == Source.SOURCE_F3) "qualcomm" else "aosp",
            ts_wall_ms = BASE_WALL_MS + s * 1_000L,
            schema_minor = 1,
        )
    }

    private fun cell(
        s: Long,
        long: String = "Synth Net",
        short: String = "Synth",
        nameLen: Int = maxOf(long.toByteArray().size, short.toByteArray().size),
        key: CellKey = TEST_CELL,
        serving: Boolean = true,
        source: Source = Source.SOURCE_FW,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = envelope(s, source, confidence).copy(
        cell_observed = CellObserved(cell = key, serving = serving, registered = serving, rsrp = -90, operator_long = long, operator_short = short, name_len = nameLen),
    )

    private fun nitz(
        s: Long,
        tz: Int? = null,
        dst: Int = 0,
        deltaMs: Long = 0L,
        nameLen: Int = 0,
        nameMalformed: Boolean = false,
        source: Source = Source.SOURCE_FW,
    ) = envelope(s, source).copy(
        network_time_observed = NetworkTimeObserved(
            tz_offset_quarter_hours = tz,
            dst = dst,
            delta_to_local_ms = deltaMs,
            operator_name_len = nameLen,
            operator_name_malformed = nameMalformed,
        ),
    )

    private fun gnss(s: Long, provider: PositionObserved.Provider = PositionObserved.Provider.PROVIDER_GNSS) = envelope(s, Source.SOURCE_FW).copy(
        position_observed = PositionObserved(provider = provider, lat_e7 = 5_000_000, lon_e7 = 5_000_000, accuracy_m = 5, valid = true),
    )

    private fun feed(vararg events: NormalizedEvent, ctx: SimContext = simContext()): List<Finding> {
        val findings = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun length(finding: Finding): Long = (finding.formatArgs.last() as FindingFormatArg.Count).value

    @Test
    fun `no state has a time deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(5, 5, 5), 0L)).isNull()
    }

    @Test
    fun `a modem log name 200 octets long is malformed with length 200`() {
        val event = cell(10, long = "", short = "", nameLen = 200, source = Source.SOURCE_F3)

        val finding = feed(event).single()

        assertThat(finding.reason).isEqualTo("network_name_malformed")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(length(finding)).isEqualTo(200)
        assertThat(finding.formatArgs.first()).isEqualTo(FindingFormatArg.Token("unknown"))
        assertThat(finding.evidenceSeqs).containsExactly(event.seq)
        assertThat(finding.cellKey).isEqualTo(TEST_CELL)
    }

    @Test
    fun `a time zone update with a 200 octet name is malformed too`() {
        val finding = feed(nitz(10, nameLen = 200, source = Source.SOURCE_F3)).single()
        assertThat(finding.reason).isEqualTo("network_name_malformed")
        assertThat(length(finding)).isEqualTo(200)
        assertThat(finding.tags).containsExactly("network_name_anomaly.source.time_update")
        assertThat(feed(nitz(20, nameLen = 12, nameMalformed = true)).single().reason).isEqualTo("network_name_malformed")
    }

    @Test
    fun `the modem log lines with SPN and short name length 6 make nothing`() {
        assertThat(feed(cell(10, long = "", short = "", nameLen = 6, source = Source.SOURCE_F3))).isEmpty()
        assertThat(feed(cell(20, long = "Synth1", short = "Synth1", nameLen = 6, source = Source.SOURCE_F3))).isEmpty()
        assertThat(feed(nitz(30, nameLen = 6))).isEmpty()
    }

    @Test
    fun `a 128 octet modem name is the longest that is well formed`() {
        assertThat(feed(cell(10, long = "", short = "", nameLen = 128, source = Source.SOURCE_F3))).isEmpty()
        assertThat(feed(cell(20, long = "", short = "", nameLen = 129, source = Source.SOURCE_F3))).hasSize(1)
    }

    @Test
    fun `an odd network time or time zone makes no name finding`() {
        feed(cell(10, key = INDIA_CELL))
        // Each of these is odd for the time-jump analyzer, which owns the reason now.
        assertThat(feed(nitz(20, tz = 32))).isEmpty()
        assertThat(feed(nitz(30, tz = 60), nitz(40, dst = 3), nitz(50, tz = 0))).isEmpty()
        assertThat(feed(gnss(60), nitz(70, deltaMs = 9_000_000L))).isEmpty()
        assertThat(analyzer.descriptor.signals.map { it.key }).containsExactly("network_name_malformed")
        assertThat(BundledAnalyzers.stringNames(DETECTOR)).doesNotContain("network_name_anomaly_reason_nitz")
    }

    @Test
    fun `a satellite fix leaves the state unchanged`() {
        val before = state
        assertThat(analyzer.onEvent(gnss(1), simContext(), before, NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `the malformed name and a modem restart on the same cell are two medium signals`() {
        val finding = feed(cell(10, long = "", short = "", nameLen = 200, source = Source.SOURCE_F3)).single()
        assertThat(analyzer.descriptor.signalClassFor("network_name_malformed", RawSeverity.LOW)).isEqualTo(SignalClass.MEDIUM)
        // The restart signal of the crash correlator is MEDIUM too, and both name the cell.
        val crashes = BundledAnalyzers.descriptor("crash-correlator")
        assertThat(crashes.signalClassFor("modem_restart", RawSeverity.LOW)).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.cellKey).isEqualTo(TEST_CELL)
        assertThat(finding.clusterKey).isNotEqualTo(Finding.NO_CLUSTER)
    }

    @Test
    fun `framework names longer than 64 characters are malformed, 64 are not`() {
        assertThat(feed(cell(10, long = "N".repeat(64)))).isEmpty()
        val finding = feed(cell(20, long = "N".repeat(65))).single()
        assertThat(finding.reason).isEqualTo("network_name_malformed")
        assertThat(length(finding)).isEqualTo(65)
    }

    @Test
    fun `framework byte lengths are UTF-8 and not over-the-air octets`() {
        // 40 Devanagari letters are 120 UTF-8 bytes: a well-formed name.
        val devanagari = "क".repeat(40)
        assertThat(feed(cell(10, long = devanagari, short = "", nameLen = 120))).isEmpty()
        val wide = "क".repeat(60)
        assertThat(feed(cell(20, long = wide, short = "", nameLen = 180, key = TEST_CELL.copy(mnc = "02")))).isEmpty()
        // A framework name cut at 256 bytes had more than 64 characters.
        assertThat(length(feed(cell(30, long = "N".repeat(64), short = "", nameLen = 300)).single())).isEqualTo(65)
    }

    @Test
    fun `control characters and decoding errors are malformed`() {
        assertThat(feed(cell(10, long = "Synth\u0007Net")).single().reason).isEqualTo("network_name_malformed")
        assertThat(feed(cell(20, long = "Synth�Net")).single().reason).isEqualTo("network_name_malformed")
        assertThat(feed(cell(30, short = "Syn\uD800")).single().reason).isEqualTo("network_name_malformed")
    }

    @Test
    fun `the same malformed name is reported once a day`() {
        val name = "N".repeat(70)
        assertThat(feed(cell(10, long = name))).hasSize(1)
        assertThat(feed(cell(20, long = name), cell(3_600, long = name))).isEmpty()
        assertThat(feed(cell(10 + DAY_S + 1, long = name))).hasSize(1)
    }

    @Test
    fun `a changed or new name for a known network makes no finding`() {
        assertThat(feed(cell(10, long = "Synth Net", short = "Synth"))).isEmpty()
        assertThat(feed(cell(20, long = "Other Net", short = "Synth"))).isEmpty()
        assertThat(feed(cell(30, long = "Synth Net", short = "Other"))).isEmpty()
    }

    @Test
    fun `neighbour cells, cells without a valid network and empty names are not compared`() {
        feed(cell(10, long = "Synth Net"))
        assertThat(feed(cell(20, long = "Other Net", serving = false))).isEmpty()
        val noPlmn = TEST_CELL.copy(mcc = "", mnc = "")
        assertThat(feed(cell(30, long = "Other Net", key = noPlmn))).isEmpty()
        assertThat(feed(cell(40, long = "", short = ""))).isEmpty()
    }

    @Test
    fun `the same malformed time update name is reported once a day`() {
        assertThat(feed(nitz(10, nameLen = 200, source = Source.SOURCE_F3))).hasSize(1)
        assertThat(feed(nitz(3_600, nameLen = 200, source = Source.SOURCE_F3))).isEmpty()
        assertThat(feed(nitz(10 + DAY_S, nameLen = 200, source = Source.SOURCE_F3))).hasSize(1)
    }

    @Test
    fun `low confidence events make nothing`() {
        assertThat(feed(cell(10, long = "N".repeat(70), confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
        assertThat(feed(cell(20, long = "N".repeat(70), confidence = Confidence.CONFIDENCE_UNSPECIFIED))).isEmpty()
    }

    @Test
    fun `a time jump backwards forgets the reports`() {
        val name = "N".repeat(70)
        assertThat(feed(cell(1_000, long = name))).hasSize(1)
        assertThat(feed(cell(1_001, long = name))).isEmpty()
        // The clock goes back.
        assertThat(feed(cell(500, long = name))).hasSize(1)
    }

    @Test
    fun `other events leave the state unchanged and ticks do nothing`() {
        val before = state
        assertThat(analyzer.onEvent(envelope(1, Source.SOURCE_FW), simContext(), before, NS).state).isSameInstanceAs(before)
        assertThat(analyzer.onTick(simContext(), before, NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `the state survives a round trip and bad bytes give the empty state`() {
        feed(gnss(1), cell(2), cell(3, long = "N".repeat(70)), nitz(4, nameLen = 200, source = Source.SOURCE_F3))
        val decoded = NetworkNameAnomalyState.decode(state)
        assertThat(decoded.reported).hasSize(2)
        assertThat(decoded.lastNs).isEqualTo(4 * NS)
        assertThat(NetworkNameAnomalyState.decode(decoded.encode())).isEqualTo(decoded)
        assertThat(NetworkNameAnomalyState.decode(ByteArray(0))).isEqualTo(NetworkNameAnomalyState())
        assertThat(NetworkNameAnomalyState.decode(state + byteArrayOf(1))).isEqualTo(NetworkNameAnomalyState())
    }

    @Test
    fun `the reports stay bounded`() {
        for (i in 0 until 40) feed(cell(10L + i, long = "N".repeat(70 + i)))
        assertThat(NetworkNameAnomalyState.decode(state).reported.size).isAtMost(NetworkNameAnomalyState.MAX_REPORTED)
    }

    @Test
    fun `a state of the first format with learned names still decodes`() {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.writeUTF("001")
            out.writeLong(NetworkNameAnomalyState.NONE)
            out.writeInt(1)
            out.writeUTF("001-01")
            out.writeUTF("L:Synth Net")
            out.writeLong(5L)
            out.writeInt(0)
            out.writeLong(7L)
        }
        val decoded = NetworkNameAnomalyState.decode(bytes.toByteArray())
        assertThat(decoded).isEqualTo(NetworkNameAnomalyState(lastNs = 7L))
    }

    @Test
    fun `a state of the second format with time data keeps only its name reports`() {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeByte(2)
            out.writeUTF("404")
            out.writeLong(3L)
            out.writeInt(2)
            out.writeUTF("name:001-01:70:12345")
            out.writeLong(4L)
            out.writeUTF("nitz:404:32:0:tz_country")
            out.writeLong(5L)
            out.writeLong(9L)
        }
        val decoded = NetworkNameAnomalyState.decode(bytes.toByteArray())
        assertThat(decoded.reported.map { it.key }).containsExactly("name:001-01:70:12345")
        assertThat(decoded.lastNs).isEqualTo(9L)
        // A damaged second format state gives the empty state.
        assertThat(NetworkNameAnomalyState.decode(bytes.toByteArray().copyOf(10))).isEqualTo(NetworkNameAnomalyState())
    }

    @Test
    fun `the name helpers handle every edge`() {
        assertThat(malformedLength("", "", 0, Source.SOURCE_FW)).isNull()
        assertThat(malformedLength("", "", 129, Source.SOURCE_QMI)).isEqualTo(129)
        assertThat(malformedLength("", "", 200, Source.SOURCE_FW)).isNull()
        assertThat(malformedLength("", "", -1, Source.SOURCE_F3)).isNull()
        assertThat(hasBadCharacters("")).isFalse()
        assertThat(hasBadCharacters("Synth 📶")).isFalse()
        assertThat(hasBadCharacters("\uDCF6")).isTrue()
        assertThat(hasBadCharacters("A\u0085")).isTrue()
        assertThat(displayToken("")).isEqualTo("unknown")
        assertThat(displayToken("   ")).isEqualTo("unknown")
        assertThat(displayToken("Net 123456789")).isEqualTo("Net_1234_6789")
        assertThat(displayToken("N".repeat(80))).hasLength(32)
        // Every token is a valid format argument.
        for (name in listOf("", "Net 123456789", "कख", "A-B.C", "N".repeat(80))) {
            FindingFormatArg.Token(displayToken(name))
        }
    }

    @Test
    fun `the descriptor copy matches the asset and compiles with the analyzer`() {
        assertThat(analyzer.descriptor).isEqualTo(BundledAnalyzers.descriptor(STEM))
        assertThat(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text(STEM))).isEqualTo(analyzer.descriptor)
        val compiled = BundledAnalyzers.compile(STEM, mapOf(NetworkNameAnomalyAnalyzer.ID to analyzer))
        assertThat(compiled.id).isEqualTo(NetworkNameAnomalyAnalyzer.ID)
        val strings = BundledAnalyzers.stringNames(DETECTOR)
        for (entry in analyzer.descriptor.unavailable) {
            val name = entry.reason.value.removePrefix("@string/")
            assertWithMessage(name).that(strings).contains(name)
        }
    }

    private companion object {
        const val STEM = "network-name-anomaly"
        const val DETECTOR = "network_name_anomaly"
        const val NS = 1_000_000_000L
        const val DAY_S = 86_400L
        const val BASE_WALL_MS = 1_700_000_000_000L
        val TEST_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
        val INDIA_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "404", mnc = "99", tac_or_lac = 1, cell_id = 4_097)
    }
}
