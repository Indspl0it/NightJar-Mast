package dev.nightjar.mast.detection.analyzers.time_jump

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.detection.analyzers.network_name_anomaly.MccTimeZones
import dev.nightjar.mast.detection.analyzers.support.AnalyzerFixtures
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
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

// Synthetic data only: test network 001-01, made-up cell IDs and operator names. The country cases
// use the country codes 404, 262 and 310 with made-up network codes and cells. The satellite fixes
// have made-up positions in open sea.

class TimeJumpAnalyzerTest {
    private val analyzer = TimeJumpAnalyzer()
    private var seq = 0L
    private var state = analyzer.initialState()

    private fun envelope(s: Long, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM): NormalizedEvent {
        seq++
        return NormalizedEvent(
            seq = seq,
            ts_elapsed_ns = s * NS,
            sim = 0,
            source = Source.SOURCE_FW,
            confidence = confidence,
            backend = "aosp",
            ts_wall_ms = BASE_WALL_MS + s * 1_000L,
            schema_minor = 1,
        )
    }

    private fun cell(
        s: Long,
        key: CellKey? = TEST_CELL,
        serving: Boolean = true,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = envelope(s, confidence).copy(
        cell_observed = CellObserved(cell = key, serving = serving, registered = serving, rsrp = -90, operator_long = "Synth Net", operator_short = "Synth", name_len = 9),
    )

    private fun nitz(
        s: Long,
        tz: Int? = null,
        dst: Int = 0,
        deltaMs: Long = 0L,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = envelope(s, confidence).copy(
        network_time_observed = NetworkTimeObserved(tz_offset_quarter_hours = tz, dst = dst, delta_to_local_ms = deltaMs),
    )

    private fun gnss(
        s: Long,
        provider: PositionObserved.Provider = PositionObserved.Provider.PROVIDER_GNSS,
        valid: Boolean = true,
        accuracy: Int = 5,
    ) = envelope(s).copy(
        position_observed = PositionObserved(provider = provider, lat_e7 = 10_000_000, lon_e7 = 10_000_000, accuracy_m = accuracy, valid = valid),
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

    private fun decoded(): TimeJumpState = TimeJumpState.decode(state)

    @Test
    fun `every fixture gives its expected findings`() {
        val dir = AnalyzerFixtures.dir(DETECTOR)
        val names = dir.toFile().list()!!
            .filter { it.endsWith(".events.jsonl") }
            .map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast(
            "time_zone_wrong_country",
            "time_zone_in_country",
            "travel_new_country",
            "travel_across_time_zones",
            "daylight_saving_change",
            "network_time_jump",
            "old_satellite_fix",
        )
        for (name in names) {
            val fixture = AnalyzerFixtures.read(DETECTOR, name)
            val replay = TimeJumpAnalyzer()
            val context = replaySimContext()
            var replayState = replay.initialState()
            val actual = ArrayList<ExpectedFinding>()
            for (event in fixture.events.events) {
                val step = replay.onEvent(event, context, replayState, event.ts_elapsed_ns)
                replayState = step.state
                step.findings.mapTo(actual) { ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs) }
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun `no state has a time deadline and ticks do nothing`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(5, 5, 5), 0L)).isNull()
        val before = state
        assertThat(analyzer.onTick(simContext(), before, NS).state).isSameInstanceAs(before)
        assertThat(analyzer.onEvent(envelope(1), simContext(), before, NS).state).isSameInstanceAs(before)
    }

    @Test
    fun `a time zone of UTC+8 from an Indian cell is odd`() {
        feed(cell(10, key = INDIA_CELL))
        val event = nitz(20, tz = 32)

        val finding = feed(event).single()

        assertThat(finding.analyzerId).isEqualTo("time_jump")
        assertThat(finding.analyzerVersion).isEqualTo(TimeJumpAnalyzer.VERSION)
        assertThat(finding.reason).isEqualTo("nitz_odd")
        assertThat(finding.signalKey).isEqualTo("time_jump.nitz_odd")
        assertThat(finding.phenomenon).isEqualTo("time_jump.nitz_odd")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.tags).containsExactly("time_jump.nitz.tz_country")
        assertThat(finding.evidenceSeqs).containsExactly(event.seq)
        assertThat(finding.formatArgs).isEmpty()
        assertThat(finding.gatesEvaluated).isEmpty()
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        assertThat(finding.tsEpochMs).isEqualTo(event.ts_wall_ms)
    }

    @Test
    fun `a high confidence event gives a high confidence finding`() {
        feed(cell(10, key = INDIA_CELL))
        assertThat(feed(nitz(20, tz = 32, confidence = Confidence.CONFIDENCE_HIGH)).single().confidence)
            .isEqualTo(Confidence.CONFIDENCE_HIGH)
    }

    @Test
    fun `UTC+5_30 from an Indian cell is normal`() {
        feed(cell(10, key = INDIA_CELL))
        assertThat(feed(nitz(20, tz = 22))).isEmpty()
    }

    @Test
    fun `a correct daylight saving change is normal in every direction`() {
        feed(cell(10, key = GERMAN_CELL), gnss(15))
        assertThat(feed(nitz(20, tz = 4, dst = 0), nitz(30, tz = 8, dst = 1), nitz(40, tz = 4, dst = 0))).isEmpty()
        // Two hours of daylight saving is a valid field value too.
        assertThat(feed(nitz(50, tz = 8, dst = 2))).isEmpty()
    }

    @Test
    fun `travel across the time zones of one country is normal`() {
        feed(cell(10, key = US_CELL), gnss(15))
        assertThat(feed(nitz(20, tz = -20), nitz(30, tz = -24), nitz(40, tz = -28), nitz(50, tz = -32))).isEmpty()
        // Daylight saving in the west: UTC-7.
        assertThat(feed(nitz(60, tz = -28, dst = 1))).isEmpty()
    }

    @Test
    fun `the new serving cell sets the country after travel`() {
        feed(cell(10, key = INDIA_CELL))
        feed(cell(20, key = GERMAN_CELL))
        assertThat(feed(nitz(30, tz = 8, dst = 1))).isEmpty()
        assertThat(feed(nitz(40, tz = 22)).single().tags).containsExactly("time_jump.nitz.tz_country")
    }

    @Test
    fun `neighbour cells, cells with no valid network and low confidence cells do not set the country`() {
        feed(cell(10, key = INDIA_CELL))
        feed(cell(20, key = GERMAN_CELL, serving = false))
        feed(cell(30, key = GERMAN_CELL.copy(mnc = "")))
        feed(cell(40, key = null))
        feed(cell(50, key = GERMAN_CELL, confidence = Confidence.CONFIDENCE_LOW))
        assertThat(decoded().servingMcc).isEqualTo("404")
        assertThat(feed(nitz(60, tz = 8)).single().tags).containsExactly("time_jump.nitz.tz_country")
    }

    @Test
    fun `the country comes from the SIM context when no serving cell was seen`() {
        val byCountry = simContext().copy(servingPlmn = null, countryMcc = "404")
        assertThat(feed(nitz(20, tz = 32), ctx = byCountry)).hasSize(1)
        val byNetwork = simContext().copy(servingPlmn = Plmn("262", "99"), countryMcc = "404")
        assertThat(feed(nitz(30, tz = 8), ctx = byNetwork)).isEmpty()
        val none = simContext().copy(servingPlmn = null, countryMcc = null)
        assertThat(feed(nitz(40, tz = 33), ctx = none)).isEmpty()
    }

    @Test
    fun `a network time two minutes from the satellite time is normal`() {
        assertThat(feed(gnss(10), nitz(20, tz = 0, deltaMs = 120_000L))).isEmpty()
        assertThat(feed(nitz(30, deltaMs = -120_000L))).isEmpty()
        assertThat(feed(nitz(40, deltaMs = 299_999L), nitz(50, deltaMs = -299_999L))).isEmpty()
    }

    @Test
    fun `a network time five minutes or more from the satellite time is odd`() {
        assertThat(feed(gnss(10), nitz(20, deltaMs = 300_000L)).single().tags).containsExactly("time_jump.nitz.time")
        // The same anomaly is held for an hour, so each case starts with a fresh state.
        state = analyzer.initialState()
        assertThat(feed(gnss(10), nitz(30, deltaMs = -300_000L)).single().tags).containsExactly("time_jump.nitz.time")
        state = analyzer.initialState()
        assertThat(feed(gnss(10), nitz(40, deltaMs = Long.MIN_VALUE)).single().tags).containsExactly("time_jump.nitz.time")
    }

    @Test
    fun `without a recent satellite fix the network time is not checked`() {
        assertThat(feed(nitz(20, deltaMs = 9_000_000L))).isEmpty()
        // A satellite fix exactly 10 minutes old still counts; one second older does not.
        assertThat(feed(gnss(100), nitz(700, deltaMs = 9_000_000L))).hasSize(1)
        assertThat(feed(nitz(701, deltaMs = 8_000_000L))).isEmpty()
        // A network, Wi-Fi or fused fix gives no satellite time.
        assertThat(feed(gnss(800, PositionObserved.Provider.PROVIDER_WIFI), nitz(801, deltaMs = 7_000_000L))).isEmpty()
        assertThat(feed(gnss(900, PositionObserved.Provider.PROVIDER_FUSED), nitz(901, deltaMs = 7_000_000L))).isEmpty()
        // An invalid fix or a fix with no accuracy is not usable.
        assertThat(feed(gnss(1_000, valid = false), nitz(1_001, deltaMs = 7_000_000L))).isEmpty()
        assertThat(feed(gnss(1_100, accuracy = 0), nitz(1_101, deltaMs = 7_000_000L))).isEmpty()
    }

    @Test
    fun `a low confidence satellite fix is not used`() {
        val fix = gnss(10).copy(confidence = Confidence.CONFIDENCE_LOW)
        assertThat(feed(fix, nitz(20, deltaMs = 9_000_000L))).isEmpty()
    }

    @Test
    fun `an offset out of range or a daylight saving value out of range is odd`() {
        assertThat(feed(nitz(10, tz = 57)).single().tags).containsExactly("time_jump.nitz.tz_range")
        assertThat(feed(nitz(20, tz = -49)).single().tags).containsExactly("time_jump.nitz.tz_range")
        assertThat(feed(nitz(30, dst = 3)).single().tags).containsExactly("time_jump.nitz.dst")
        assertThat(feed(nitz(40, dst = -1)).single().tags).containsExactly("time_jump.nitz.dst")
        assertThat(feed(nitz(50, tz = 56), nitz(60, tz = -48), nitz(70, dst = 2))).isEmpty()
    }

    @Test
    fun `several odd parts give one finding with every part as a tag`() {
        feed(cell(10, key = INDIA_CELL), gnss(15))
        val finding = feed(nitz(20, tz = 60, dst = 3, deltaMs = 600_000L)).single()
        assertThat(finding.tags).containsExactly("time_jump.nitz.tz_range", "time_jump.nitz.dst", "time_jump.nitz.time").inOrder()
    }

    @Test
    fun `an absent offset or an unknown country gives no country check`() {
        feed(cell(10, key = INDIA_CELL))
        assertThat(feed(nitz(20, tz = null))).isEmpty()
        // The test network 001 is not in the table.
        feed(cell(30))
        assertThat(feed(nitz(40, tz = 32))).isEmpty()
    }

    @Test
    fun `an offset of 0 that the network sent is checked against the country`() {
        feed(cell(10, key = INDIA_CELL))
        assertThat(feed(nitz(20, tz = 0)).single().tags).containsExactly("time_jump.nitz.tz_country")
    }

    @Test
    fun `the same time anomaly is reported once an hour`() {
        assertThat(feed(nitz(10, tz = 60))).hasSize(1)
        assertThat(feed(nitz(20, tz = 60), nitz(3_609, tz = 60))).isEmpty()
        assertThat(feed(nitz(10 + 3_600, tz = 60))).hasSize(1)
        // A different anomaly is reported at once.
        assertThat(feed(nitz(3_620, tz = -60))).hasSize(1)
    }

    @Test
    fun `low confidence time updates make nothing`() {
        assertThat(feed(nitz(10, tz = 60, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
        assertThat(feed(nitz(20, tz = 60, confidence = Confidence.CONFIDENCE_UNSPECIFIED))).isEmpty()
        assertThat(decoded().lastNs).isEqualTo(20 * NS)
    }

    @Test
    fun `a time jump backwards forgets the satellite time and the reports and keeps the country`() {
        feed(cell(1_000, key = INDIA_CELL), gnss(1_001))
        assertThat(feed(nitz(1_002, tz = 32))).hasSize(1)
        // The event clock goes back.
        assertThat(feed(nitz(500, deltaMs = 9_000_000L))).isEmpty()
        assertThat(decoded().gnssNs).isEqualTo(TimeJumpState.NONE)
        assertThat(decoded().servingMcc).isEqualTo("404")
        assertThat(feed(nitz(501, tz = 32))).hasSize(1)
    }

    @Test
    fun `the state survives a round trip and bad bytes give the empty state`() {
        feed(cell(1, key = INDIA_CELL), gnss(2), nitz(3, tz = 60), nitz(4, tz = 32))
        val decoded = decoded()
        assertThat(decoded.servingMcc).isEqualTo("404")
        assertThat(decoded.gnssNs).isEqualTo(2 * NS)
        assertThat(decoded.reported).hasSize(2)
        assertThat(decoded.lastNs).isEqualTo(4 * NS)
        assertThat(TimeJumpState.decode(decoded.encode())).isEqualTo(decoded)
        assertThat(TimeJumpState.decode(ByteArray(0))).isEqualTo(TimeJumpState())
        assertThat(TimeJumpState.decode(state + byteArrayOf(1))).isEqualTo(TimeJumpState())
        assertThat(TimeJumpState.decode(state.copyOf(state.size - 1))).isEqualTo(TimeJumpState())
        val wrongFormat = state.copyOf().also { it[0] = 9 }
        assertThat(TimeJumpState.decode(wrongFormat)).isEqualTo(TimeJumpState())
    }

    @Test
    fun `a damaged state does not throw and starts over`() {
        val step = analyzer.onEvent(nitz(10, tz = 60), simContext(), byteArrayOf(1, 2, 3), 10 * NS)
        assertThat(step.findings).hasSize(1)
        assertThat(TimeJumpState.decode(step.state).lastNs).isEqualTo(10 * NS)
    }

    @Test
    fun `the reports stay bounded`() {
        for (i in 0 until 40) feed(nitz(10L + i, tz = 57 + i))
        assertThat(decoded().reported.size).isAtMost(TimeJumpState.MAX_REPORTED)
        val many = TimeJumpState(reported = (0 until 40).map { TimeReport("k$it", it.toLong()) })
        assertThat(TimeJumpState.decode(many.encode()).reported).hasSize(TimeJumpState.MAX_REPORTED)
    }

    @Test
    fun `the zone table has valid entries with daylight saving offsets`() {
        assertThat(MccTimeZones.of("404")?.quarterHours).containsExactly(22)
        assertThat(MccTimeZones.of("429")?.quarterHours).containsExactly(23)
        assertThat(MccTimeZones.of("262")?.quarterHours).containsExactly(4, 8)
        assertThat(MccTimeZones.of("310")?.quarterHours).containsAtLeast(-20, -32, -40)
        assertThat(MccTimeZones.of("001")).isNull()
        for (mcc in (200..799).map { it.toString() }) {
            val zones = MccTimeZones.of(mcc) ?: continue
            assertWithMessage(mcc).that(zones.quarterHours).isNotEmpty()
            for (q in zones.quarterHours) {
                assertWithMessage(mcc).that(q).isIn(MccTimeZones.MIN_QUARTER_HOURS..MccTimeZones.MAX_QUARTER_HOURS)
            }
        }
    }

    @Test
    fun `the descriptor copy matches the asset and compiles with the analyzer`() {
        val asset = BundledAnalyzers.descriptor(STEM)
        assertThat(analyzer.descriptor).isEqualTo(asset)
        assertThat(AnalyzerDescriptorYaml.decode(TimeJumpDescriptor.YAML)).isEqualTo(asset)
        assertThat(analyzer.meta.requires).isEqualTo(asset.requires.all.toSet())
        assertThat(analyzer.meta.version).isEqualTo(asset.version)
        assertThat(asset.signals.map { it.key }).containsExactlyElementsIn(TimeJumpAnalyzer.REASONS)
        assertThat(asset.gates).isEmpty()
        assertThat(asset.featureId).isEqualTo("nitz_jump")
        val compiled = BundledAnalyzers.compile(STEM, mapOf(TimeJumpAnalyzer.ID to analyzer))
        assertThat(compiled.id).isEqualTo(TimeJumpAnalyzer.ID)
        val strings = BundledAnalyzers.stringNames(DETECTOR)
        val names = asset.unavailable.map { it.reason.value } +
            listOf(asset.strings.title.value, asset.strings.summary.value) +
            asset.strings.innocentCauses.map { it.value } +
            asset.strings.whatToDo.map { it.value }
        for (name in names.map { it.removePrefix("@string/") }) {
            assertWithMessage(name).that(strings).contains(name)
        }
    }

    @Test
    fun `the reason keeps the signal class and incident type it had in the network name detector`() {
        assertThat(analyzer.descriptor.signalClassFor("nitz_odd", RawSeverity.LOW)).isEqualTo(SignalClass.WEAK)
        assertThat(analyzer.descriptor.incidentTypeFor("nitz_odd")).isEqualTo(IncidentType.UNTRUSTED_TOWER)
    }

    private companion object {
        const val STEM = "time-jump"
        const val DETECTOR = "time_jump"
        const val NS = 1_000_000_000L
        const val BASE_WALL_MS = 1_700_000_000_000L
        val TEST_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
        val INDIA_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "404", mnc = "99", tac_or_lac = 1, cell_id = 4_097)
        val GERMAN_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "262", mnc = "99", tac_or_lac = 7, cell_id = 8_001)
        val US_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "310", mnc = "999", tac_or_lac = 3, cell_id = 5_001)
    }
}
