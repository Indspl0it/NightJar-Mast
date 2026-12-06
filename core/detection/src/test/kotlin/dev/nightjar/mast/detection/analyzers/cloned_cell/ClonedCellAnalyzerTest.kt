package dev.nightjar.mast.detection.analyzers.cloned_cell

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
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
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.random.Random

class ClonedCellAnalyzerTest {
    private val analyzer = ClonedCellAnalyzer()
    private var seq = 0L

    private fun record(
        atNs: Long,
        pci: Int?,
        arfcn: Int?,
        cellId: Long = NCI,
        netType: NetType = NetType.NET_TYPE_NR_SA,
        sim: Int = 0,
        serving: Boolean = true,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
        mnc: String = "01",
    ) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
        cell_observed = CellObserved(
            cell = CellKey(net_type = netType, mcc = "001", mnc = mnc, tac_or_lac = 4660, cell_id = cellId, pci = pci, arfcn = arfcn),
            serving = serving,
            registered = serving,
            rsrp = -90,
            rsrq = Int.MIN_VALUE,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    @Test
    fun `one NCI on a second physical cell ID within the window is a medium finding`() {
        val lane = Lane(analyzer)
        val first = record(BASE_NS, pci = 618, arfcn = 627_360)
        val second = record(BASE_NS + 180 * SECOND_NS, pci = 401, arfcn = 627_360)
        assertThat(lane.feed(first)).isEmpty()
        val finding = lane.feed(second).single()
        assertThat(finding.reason).isEqualTo(ClonedCellAnalyzer.REASON)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        // A framework can report a stale cell ID with a new physical cell ID: never STRONG alone.
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactly(first.seq, second.seq).inOrder()
        assertThat(finding.cellKey?.pci).isEqualTo(401)
    }

    @Test
    fun `a second channel number is a clone too, also for LTE and for a neighbour record`() {
        val lane = Lane(analyzer)
        lane.feed(record(BASE_NS, pci = 17, arfcn = 1300, cellId = ECI, netType = NetType.NET_TYPE_LTE))
        assertThat(lane.feed(record(BASE_NS + 60 * SECOND_NS, pci = 17, arfcn = 6300, cellId = ECI, netType = NetType.NET_TYPE_LTE, serving = false)))
            .hasSize(1)
    }

    @Test
    fun `the same NCI with the same physical cell ID and channel gives nothing`() {
        val lane = Lane(analyzer)
        repeat(20) { lane.feed(record(BASE_NS + it * 60 * SECOND_NS, pci = 618, arfcn = 627_360)) }
        assertThat(lane.findings).isEmpty()
    }

    @Test
    fun `sentinel, missing and out-of-range values are ignored`() {
        val lane = Lane(analyzer)
        lane.feed(record(BASE_NS, pci = 618, arfcn = 627_360))
        val at = BASE_NS + 60 * SECOND_NS
        assertThat(lane.feed(record(at, pci = 401, arfcn = 627_360, cellId = Long.MAX_VALUE))).isEmpty()
        assertThat(lane.feed(record(at, pci = Int.MAX_VALUE, arfcn = 627_360))).isEmpty()
        assertThat(lane.feed(record(at, pci = 401, arfcn = Int.MAX_VALUE))).isEmpty()
        assertThat(lane.feed(record(at, pci = null, arfcn = 627_360))).isEmpty()
        assertThat(lane.feed(record(at, pci = 401, arfcn = null))).isEmpty()
        // A 5G non-standalone record without an NCI.
        assertThat(lane.feed(record(at, pci = 401, arfcn = 627_360, cellId = 0L, netType = NetType.NET_TYPE_NR_NSA))).isEmpty()
        assertThat(lane.feed(record(at, pci = 401, arfcn = 627_360, cellId = -1L))).isEmpty()
        assertThat(ClonedCellAnalyzer.sightingOf(CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", cell_id = 5L, pci = 1, arfcn = 1), 0L, 1L))
            .isNull()
    }

    @Test
    fun `unknown input never gives the finding`() {
        // Below medium confidence.
        val low = Lane(analyzer)
        low.feed(record(BASE_NS, pci = 618, arfcn = 627_360))
        val step = analyzer.onEvent(
            record(BASE_NS + SECOND_NS, pci = 401, arfcn = 627_360, confidence = Confidence.CONFIDENCE_LOW),
            simContext(),
            low.stateBytes(),
            BASE_NS + SECOND_NS,
        )
        assertThat(step.findings).isEmpty()

        // A device-wide record does not say which SIM saw it.
        val device = Lane(analyzer)
        device.feed(record(BASE_NS, pci = 618, arfcn = 627_360))
        assertThat(device.feed(record(BASE_NS + SECOND_NS, pci = 401, arfcn = 627_360, sim = -1))).isEmpty()
    }

    @Test
    fun `another network code or another ID space is another tower`() {
        val lane = Lane(analyzer)
        lane.feed(record(BASE_NS, pci = 618, arfcn = 627_360))
        assertThat(lane.feed(record(BASE_NS + SECOND_NS, pci = 401, arfcn = 627_360, mnc = "02"))).isEmpty()
        assertThat(lane.feed(record(BASE_NS + 2 * SECOND_NS, pci = 401, arfcn = 1300, netType = NetType.NET_TYPE_LTE))).isEmpty()
    }

    @Test
    fun `sightings older than the window are forgotten`() {
        val lane = Lane(analyzer)
        lane.feed(record(BASE_NS, pci = 618, arfcn = 627_360))
        assertThat(lane.feed(record(BASE_NS + ClonedCellAnalyzer.CLONE_WINDOW_NS + SECOND_NS, pci = 401, arfcn = 627_360))).isEmpty()
        lane.tick(BASE_NS + 3 * ClonedCellAnalyzer.CLONE_WINDOW_NS)
        assertThat(ClonedCellState.decode(lane.stateBytes()).sightings).isEmpty()
    }

    @Test
    fun `a tower that flips between two physical cell IDs gives one finding per window`() {
        val lane = Lane(analyzer)
        for (i in 0 until 10) {
            lane.feed(record(BASE_NS + i * 60 * SECOND_NS, pci = if (i % 2 == 0) 618 else 401, arfcn = 627_360))
        }
        assertThat(lane.findings).hasSize(1)
        // Past the window from the first finding, a new mismatch reports again.
        val later = BASE_NS + 60 * SECOND_NS + ClonedCellAnalyzer.CLONE_WINDOW_NS + SECOND_NS
        lane.feed(record(later - 30 * SECOND_NS, pci = 618, arfcn = 627_360))
        assertThat(lane.feed(record(later, pci = 401, arfcn = 627_360))).hasSize(1)
    }

    @Test
    fun `the map is bounded and the state survives a checkpoint`() {
        val lane = Lane(analyzer)
        for (i in 1..(ClonedCellState.MAX_TOWERS + 50)) {
            lane.feed(record(BASE_NS + i * SECOND_NS, pci = 1, arfcn = 627_360, cellId = i.toLong()))
        }
        val state = ClonedCellState.decode(lane.stateBytes())
        assertThat(state.sightings).hasSize(ClonedCellState.MAX_TOWERS)
        assertThat(state.sightings.none { it.cellId == 1L }).isTrue()
        assertThat(state.encode()).isEqualTo(lane.stateBytes())

        val random = Random(11)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 120))
            analyzer.onEvent(record(BASE_NS, pci = 1, arfcn = 1), simContext(), junk, BASE_NS)
            analyzer.onTick(simContext(), junk, BASE_NS)
        }
        assertThat(ClonedCellState.decode(byteArrayOf(1, 0, 0, 0, 9))).isEqualTo(ClonedCellState())
    }

    @Test
    fun `old sightings set no deadline because a tick only drops them`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), BASE_NS)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), BASE_NS)).isNull()
        val lane = Lane(analyzer)
        lane.feed(record(BASE_NS, pci = 1, arfcn = 627_360, cellId = 5L))
        lane.feed(record(BASE_NS + SECOND_NS, pci = 1, arfcn = 627_360, cellId = 6L))
        assertThat(analyzer.nextDeadlineNs(lane.stateBytes(), BASE_NS)).isNull()
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = assetDescriptor("cloned-cell")
        val own = analyzer.descriptor
        assertThat(own.id).isEqualTo(asset.id)
        assertThat(own.version).isEqualTo(asset.version)
        assertThat(own.implementation).isEqualTo(asset.implementation)
        assertThat(own.requires).isEqualTo(asset.requires)
        assertThat(own.consumes).isEqualTo(asset.consumes)
        assertThat(own.minConfidence).isEqualTo(asset.minConfidence)
        assertThat(own.gates).isEqualTo(asset.gates)
        assertThat(own.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
            .isEqualTo(asset.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
        assertThat(own.tiers).isEqualTo(asset.tiers)
        assertThat(asset.signals.single().resolvedClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(asset.signals.single().raw).isEqualTo(RawSeverity.HIGH)
    }

    @Test
    fun `a missing required capability blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("cloned-cell")
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.cell.serving") to Availability(AvailabilityStatus.UNAVAILABLE, "no_source", null, AvailabilityConfidence.PROBED),
            ),
            reachableConfidence = mapOf("CellObserved" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(CapabilityId("obs.cell.serving") to setOf("CellObserved")),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs).map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("cloned_cell_unavailable_")
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(ClonedCellAnalyzer.ID))
        assertThat(all.size).isAtLeast(3)
        for (fixture in all) {
            val found = laneFor(analyzer, fixture).feedAll(fixture.events.events)
            assertWithMessage(fixture.name)
                .that(found.map { Triple(it.reason, it.rawSeverity, it.evidenceSeqs) })
                .isEqualTo(fixture.expected.map { Triple(it.reason, it.severity, it.evidenceSeqs) })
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

    private companion object {
        const val NCI = 0x0012_3456_7L
        const val ECI = 0x0012_345L
    }
}
