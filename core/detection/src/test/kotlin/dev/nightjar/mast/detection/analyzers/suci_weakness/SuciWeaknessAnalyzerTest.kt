package dev.nightjar.mast.detection.analyzers.suci_weakness

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.analyzers.network_downgrade.BASE_NS
import dev.nightjar.mast.detection.analyzers.network_downgrade.BASE_WALL_MS
import dev.nightjar.mast.detection.analyzers.network_downgrade.CORPUS
import dev.nightjar.mast.detection.analyzers.network_downgrade.Lane
import dev.nightjar.mast.detection.analyzers.network_downgrade.SECOND_NS
import dev.nightjar.mast.detection.analyzers.network_downgrade.assetDescriptor
import dev.nightjar.mast.detection.analyzers.network_downgrade.corpus
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import dev.nightjar.mast.detection.analyzers.network_downgrade.simContext
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source
import nightjar.contract.v1.SuciProvisioning
import org.junit.Test
import kotlin.random.Random

/** The SIM ID hiding report. The move off 5G standalone is tested with the network type drop detector. */
class SuciWeaknessAnalyzerTest {
    private val analyzer = SuciWeaknessAnalyzer()
    private var seq = 0L

    private fun base(atNs: Long, sim: Int, confidence: Confidence = Confidence.CONFIDENCE_HIGH) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_QMI,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    private fun suci(
        atNs: Long,
        scheme: Int = 1,
        key: Boolean = true,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = base(atNs, sim, confidence).copy(
        suci_provisioning = SuciProvisioning(
            scheme_id = scheme,
            hn_key_present = key,
            hn_key_id = if (key) 1 else 0,
            calc_on = SuciProvisioning.CalcOn.CALC_ON_USIM,
            sa_capable = true,
        ),
    )

    private fun simChanged(atNs: Long, sim: Int = 0) = base(atNs, sim).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED))

    /** The event as the bridge makes it from the SIM files: the phone calculates, no SA flag. */
    private fun bridgeSuci(atNs: Long, scheme: Int, key: Boolean, sim: Int = 0) = base(atNs, sim).copy(
        suci_provisioning = SuciProvisioning(
            scheme_id = scheme,
            hn_key_present = key,
            hn_key_id = if (key) 1 else 0,
            calc_on = SuciProvisioning.CalcOn.CALC_ON_ME,
            sa_capable = false,
        ),
    )

    @Test
    fun `the report is an Info row of the identity category and never above Info`() {
        val finding = Lane(analyzer).feed(bridgeSuci(BASE_NS, scheme = 0, key = false)).single()
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.signalKey).isEqualTo("suci_weakness.suci_null_scheme")
        assertThat(analyzer.descriptor.severityOut).containsExactly(RawSeverity.INFO)
        assertThat(analyzer.descriptor.signalFor(SuciWeaknessAnalyzer.REASON_NULL)?.raw).isEqualTo(RawSeverity.INFO)
    }

    @Test
    fun `an event from the bridge with the phone calculation and no SA flag reports the null scheme`() {
        val lane = Lane(analyzer)
        assertThat(lane.feed(bridgeSuci(BASE_NS, scheme = 0, key = false))).hasSize(1)
        // The second SIM reports on its own and does not use up the first SIM.
        val second = Lane(analyzer, 1)
        assertThat(second.feed(bridgeSuci(BASE_NS, scheme = 0, key = false, sim = 1))).hasSize(1)
    }

    @Test
    fun `a protected result gives no report and leaves the report flag clear`() {
        val lane = Lane(analyzer)
        assertThat(lane.feed(bridgeSuci(BASE_NS, scheme = 1, key = true))).isEmpty()
        assertThat(SuciWeaknessState.decode(lane.stateBytes()).nullReported).isFalse()
        // A later null result of the same SIM load still reports.
        assertThat(lane.feed(bridgeSuci(BASE_NS + SECOND_NS, scheme = 0, key = false))).hasSize(1)
    }

    @Test
    fun `an event with no SUCI body and no SIM change makes no report and no state change`() {
        val lane = Lane(analyzer)
        assertThat(lane.feed(base(BASE_NS, 0))).isEmpty()
        assertThat(SuciWeaknessState.decode(lane.stateBytes())).isEqualTo(SuciWeaknessState())
    }

    @Test
    fun `the null scheme gives one information-only report per SIM load`() {
        val lane = Lane(analyzer)
        val first = suci(BASE_NS, scheme = 0, key = false)
        val finding = lane.feed(first).single()
        assertThat(finding.reason).isEqualTo(SuciWeaknessAnalyzer.REASON_NULL)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        assertThat(finding.evidenceSeqs).containsExactly(first.seq)
        assertThat(lane.feed(suci(BASE_NS + SECOND_NS, scheme = 0, key = false))).isEmpty()

        // A new SIM load reports again.
        lane.feed(simChanged(BASE_NS + 2 * SECOND_NS))
        assertThat(lane.feed(suci(BASE_NS + 3 * SECOND_NS, scheme = 0))).hasSize(1)
    }

    @Test
    fun `no home network key is off, a scheme with a key is on, and another SIM never counts`() {
        val noKey = Lane(analyzer)
        assertThat(noKey.feed(suci(BASE_NS, scheme = 1, key = false)).single().reason).isEqualTo(SuciWeaknessAnalyzer.REASON_NULL)
        val on = Lane(analyzer)
        assertThat(on.feed(suci(BASE_NS, scheme = 2, key = true))).isEmpty()
        val other = Lane(analyzer)
        assertThat(other.feed(suci(BASE_NS, scheme = 0, sim = 1))).isEmpty()
        // A SIM change of the other SIM does not start a new load on this SIM.
        val lane = Lane(analyzer)
        assertThat(lane.feed(suci(BASE_NS, scheme = 0))).hasSize(1)
        lane.feed(simChanged(BASE_NS + SECOND_NS, sim = 1))
        assertThat(lane.feed(suci(BASE_NS + 2 * SECOND_NS, scheme = 0))).isEmpty()
    }

    @Test
    fun `a report below medium confidence is not made and does not use up the SIM load`() {
        val lane = Lane(analyzer)
        // The lane drops the low-confidence event before the analyzer, as the scheduler does.
        assertThat(lane.feed(suci(BASE_NS, scheme = 0, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
        // The analyzer itself also refuses a low rank when it gets one.
        val step = analyzer.onEvent(suci(BASE_NS, scheme = 0, confidence = Confidence.CONFIDENCE_LOW), simContext(), analyzer.initialState(), BASE_NS)
        assertThat(step.findings).isEmpty()
        assertThat(SuciWeaknessState.decode(step.state).nullReported).isFalse()
        assertThat(lane.feed(suci(BASE_NS + SECOND_NS, scheme = 0))).hasSize(1)
    }

    @Test
    fun `network type events are not read any more`() {
        assertThat(analyzer.descriptor.consumes).containsExactly("SuciProvisioning", "SimChanged")
        assertThat(analyzer.descriptor.signalFor("sa_pushed_to_nsa")).isNull()
        val lane = Lane(analyzer)
        lane.feed(suci(BASE_NS))
        val move = base(BASE_NS + 300 * SECOND_NS, 0).copy(
            net_type_changed = NetTypeChanged(from_net_type = NetType.NET_TYPE_NR_SA, to_net_type = NetType.NET_TYPE_LTE),
        )
        assertThat(lane.feed(move)).isEmpty()
    }

    @Test
    fun `no deadline, and the state survives a checkpoint while a broken state never throws`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2), 0L)).isNull()

        val lane = Lane(analyzer)
        lane.feed(suci(BASE_NS, scheme = 0))
        val bytes = lane.stateBytes()
        val restored = SuciWeaknessState.decode(bytes)
        assertThat(restored.encode()).isEqualTo(bytes)
        assertThat(restored.nullReported).isTrue()

        val random = Random(13)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 80))
            analyzer.onEvent(suci(BASE_NS, scheme = 0), simContext(), junk, BASE_NS)
            analyzer.onTick(simContext(), junk, BASE_NS)
        }
        assertThat(SuciWeaknessState.decode(byteArrayOf(1, 2))).isEqualTo(SuciWeaknessState())
    }

    private fun step(event: NormalizedEvent, state: ByteArray) = analyzer.onEvent(event, simContext(), state, event.ts_elapsed_ns)

    @Test
    fun `the report survives a lane reset, a bridge reconnect and a restart of the phone`() {
        val first = step(suci(BASE_NS, scheme = 0, key = false), analyzer.initialState())
        assertThat(first.findings).hasSize(1)
        val history = analyzer.exportHistory(first.state)!!
        assertThat(analyzer.historyVersion).isEqualTo(SuciWeaknessAnalyzer.HISTORY_VERSION)
        // A second export of the history gives the same bytes, and the history reads back as it is.
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)

        // A lane reset after a gap: the bridge connects again and reads the same SIM. No second report.
        val restored = analyzer.importHistory(history)!!
        assertThat(step(suci(BASE_NS + 600 * SECOND_NS, scheme = 0, key = false), restored).findings).isEmpty()
        // A restart of the phone: the elapsed clock starts again from a smaller time.
        assertThat(step(suci(5 * SECOND_NS, scheme = 0, key = false), restored).findings).isEmpty()
        // The control: with no history the same read reports again.
        assertThat(step(suci(BASE_NS + 600 * SECOND_NS, scheme = 0, key = false), analyzer.initialState()).findings)
            .hasSize(1)

        // A SIM change after the restore starts a new SIM load, which reports.
        val changed = step(simChanged(BASE_NS + 700 * SECOND_NS), restored)
        assertThat(step(suci(BASE_NS + 701 * SECOND_NS, scheme = 0, key = false), changed.state).findings).hasSize(1)
    }

    @Test
    fun `a report holds back a repeat for 24 hours and then reports again`() {
        val first = step(suci(BASE_NS, scheme = 0, key = false), analyzer.initialState())
        val window = SuciWeaknessState.REPORT_WINDOW_NS
        assertThat(step(suci(BASE_NS + window - SECOND_NS, scheme = 0, key = false), first.state).findings).isEmpty()
        assertThat(step(suci(BASE_NS + window, scheme = 0, key = false), first.state).findings).hasSize(1)

        // After a restore the window goes on from where it stopped: the time of the gap is not counted.
        val restored = analyzer.importHistory(analyzer.exportHistory(first.state)!!)!!
        val back = step(suci(BASE_NS + 100 * SECOND_NS, scheme = 0, key = false), restored)
        assertThat(back.findings).isEmpty()
        assertThat(step(suci(BASE_NS + 100 * SECOND_NS + window - SECOND_NS, scheme = 0, key = false), back.state).findings)
            .isEmpty()
        assertThat(step(suci(BASE_NS + 100 * SECOND_NS + window, scheme = 0, key = false), back.state).findings)
            .hasSize(1)

        // An elapsed clock that goes back never repeats the report.
        assertThat(step(suci(BASE_NS - 50 * SECOND_NS, scheme = 0, key = false), first.state).findings).isEmpty()
    }

    @Test
    fun `the history is empty for a new state, a stale report, machine state only or broken bytes`() {
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(SuciWeaknessState(lastNs = 5L).encode())).isNull()
        val stale = SuciWeaknessState(reportedNs = 0L, lastNs = SuciWeaknessState.REPORT_WINDOW_NS + 1L)
        assertThat(analyzer.exportHistory(stale.encode())).isNull()
        assertThat(analyzer.exportHistory(byteArrayOf(1, 2, 3))).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.importHistory(byteArrayOf(1, 2, 3))).isNull()
        // An age that is not shorter than the window is not read.
        val bad = SuciWeaknessState(reportedNs = SuciWeaknessState.REPORT_WINDOW_NS, ageBased = true)
        assertThat(analyzer.importHistory(bad.encode())).isNull()
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = assetDescriptor("suci-weakness")
        val own = analyzer.descriptor
        assertThat(own.id).isEqualTo(asset.id)
        assertThat(own.version).isEqualTo(asset.version)
        assertThat(own.featureId).isEqualTo(asset.featureId)
        assertThat(own.implementation).isEqualTo(asset.implementation)
        assertThat(own.requires).isEqualTo(asset.requires)
        assertThat(own.optional).isEqualTo(asset.optional)
        assertThat(own.consumes).isEqualTo(asset.consumes)
        assertThat(own.minConfidence).isEqualTo(asset.minConfidence)
        assertThat(own.severityOut).isEqualTo(asset.severityOut)
        assertThat(own.gates).isEqualTo(asset.gates)
        assertThat(own.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
            .isEqualTo(asset.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
        assertThat(own.signals.map { it.incidentType }).isEqualTo(asset.signals.map { it.incidentType })
        assertThat(own.tiers).isEqualTo(asset.tiers)
    }

    @Test
    fun `a missing SIM profile blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("suci-weakness")
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.sim.suci_profile") to Availability(AvailabilityStatus.UNAVAILABLE, "no_source", null, AvailabilityConfidence.PROBED),
            ),
            reachableConfidence = mapOf("SuciProvisioning" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(CapabilityId("obs.sim.suci_profile") to setOf("SuciProvisioning")),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs).map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("suci_weakness_unavailable_")
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(SuciWeaknessAnalyzer.ID))
        assertThat(all.size).isAtLeast(3)
        for (fixture in all) {
            val found = laneFor(analyzer, fixture).feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
            fixture.expected.forEach { assertThat(it.analyzer).isEqualTo(SuciWeaknessAnalyzer.ID) }
        }
    }

    @Test
    fun `the reference captures give no finding on either SIM`() {
        for (name in CORPUS) {
            val events = corpus(name)
            for (sim in 0..1) {
                assertWithMessage("$name SIM $sim").that(Lane(analyzer, sim).feedAll(events)).isEmpty()
            }
        }
    }
}
