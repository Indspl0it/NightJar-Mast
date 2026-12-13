package dev.nightjar.mast.detection.analyzers.lonesome_cell

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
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
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import nightjar.contract.v1.SystemInfoObserved
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.random.Random

class LonesomeCellAnalyzerTest {
    private val analyzer = LonesomeCellAnalyzer()
    private var seq = 0L

    private fun base(atNs: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    private fun key(cellId: Long, tac: Int = SERVING_TAC, netType: NetType = NetType.NET_TYPE_LTE) =
        CellKey(net_type = netType, mcc = "001", mnc = "01", tac_or_lac = tac, cell_id = cellId, pci = 17, arfcn = 1300)

    /** A framework serving cell record. The context stage makes [cellId] the serving cell of the SIM. */
    private fun serving(
        atNs: Long,
        neighbours: Int = 0,
        cellId: Long = SERVING,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
        netType: NetType = NetType.NET_TYPE_LTE,
    ) =
        base(atNs, sim, confidence).copy(
            cell_observed = CellObserved(
                cell = key(cellId, netType = netType),
                serving = true,
                registered = true,
                rsrp = -90,
                rsrq = Int.MIN_VALUE,
                sinr = Int.MIN_VALUE,
                rssi = Int.MIN_VALUE,
                neighbour_count = neighbours,
            ),
        )

    private fun neighbour(atNs: Long, tac: Int, netType: NetType = NetType.NET_TYPE_LTE) = base(atNs).copy(
        cell_observed = CellObserved(
            cell = key(0L, tac, netType),
            serving = false,
            registered = false,
            rsrp = -100,
            rsrq = Int.MIN_VALUE,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    private fun sib(
        atNs: Long,
        name: String,
        count: Int = 0,
        complete: Boolean? = true,
        netType: NetType = NetType.NET_TYPE_LTE,
        cellId: Long = SERVING,
        tacs: List<Int> = emptyList(),
        cellTac: Int = SERVING_TAC,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = base(atNs, sim, confidence).copy(
        system_info_observed = SystemInfoObserved(
            sib = name,
            cell = key(cellId, cellTac, netType),
            neighbour_tacs = tacs,
            neighbour_count = if (count == 0) tacs.size else count,
            chain_complete = complete,
        ),
    )

    /** A 2G neighbour list block as the bridge sends it: no cell, it belongs to the serving cell. */
    private fun block2g(
        atNs: Long,
        name: String,
        count: Int = 0,
        complete: Boolean = true,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = base(atNs, sim, confidence).copy(
        system_info_observed = SystemInfoObserved(sib = name, neighbour_count = count, chain_complete = complete),
    )

    /** A 2G type 3 record of [cellId]. [more] says that it announces SI2ter or SI2quater. */
    private fun si3(atNs: Long, cellId: Long = SERVING, more: Boolean = false, confidence: Confidence = Confidence.CONFIDENCE_MEDIUM) =
        base(atNs, 0, confidence).copy(
            system_info_observed = SystemInfoObserved(sib = "si3", cell = key(cellId, netType = NetType.NET_TYPE_GSM), chain_complete = !more),
        )

    /**
     * The blocks of a tower that lists no neighbour at [atNs]: an empty SIB4 and an empty SIB5 on
     * LTE; on 2G an empty SI2 and the SI3 of the tower that announces nothing more. The last block
     * completes the proof.
     */
    private fun emptyBlocks(
        atNs: Long,
        cellId: Long = SERVING,
        netType: NetType = NetType.NET_TYPE_LTE,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ): Array<NormalizedEvent> = if (netType == NetType.NET_TYPE_GSM) {
        arrayOf(block2g(atNs, "si2", confidence = confidence), si3(atNs + SECOND_NS, cellId, confidence = confidence))
    } else {
        arrayOf(
            sib(atNs, "SIB4", netType = netType, cellId = cellId, confidence = confidence),
            sib(atNs + SECOND_NS, "SIB5", netType = netType, cellId = cellId, confidence = confidence),
        )
    }

    /** The framework reports [cellId] as the serving cell, then the tower broadcasts no neighbour list. */
    private fun lonesomeTower(atNs: Long, cellId: Long = SERVING, netType: NetType = NetType.NET_TYPE_LTE): Array<NormalizedEvent> =
        arrayOf(serving(atNs, cellId = cellId, netType = netType), *emptyBlocks(atNs + SECOND_NS, cellId, netType))

    private fun enforcement(atNs: Long, phase: EnforcementEvent.Phase, txn: Long = 3L, action: String = "block_3g") = base(atNs, sim = -1).copy(
        enforcement_event = EnforcementEvent(feature_id = action, action_id = action, txn_id = txn, phase = phase),
    )

    private fun registration(atNs: Long, state: RegistrationState.State) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        registration_state = RegistrationState(state = state, net_type = NetType.NET_TYPE_LTE, plmn_mcc = "001", plmn_mnc = "01", sim_present = true),
    )

    /** A SIM context whose serving cell is [cellKey]. */
    private fun servingContext(cellKey: CellKey?): SimContext = simContext().copy(cellKey = cellKey, netType = cellKey?.net_type)

    /**
     * A lane whose serving cell is [cellId] at the start. The context follows the serving cell
     * records, as the context stage of the app does.
     */
    private fun towerLane(
        cellId: Long = SERVING,
        netType: NetType = NetType.NET_TYPE_LTE,
        tac: Int = SERVING_TAC,
        emergencyCall: Boolean = false,
    ): Lane = Lane(analyzer, context = servingContext(key(cellId, tac, netType)), emergencyCall = emergencyCall, followServingCell = true)

    /** A lane with no known serving cell at the start. */
    private fun unknownLane(): Lane = Lane(analyzer, followServingCell = true)

    /** The time after the own-change window, so the own-change state is known. */
    private val start = BASE_NS + 200 * SECOND_NS

    /** Starts the watch at [BASE_NS] with a quiet event. */
    private fun watched(lane: Lane): Lane = lane.also { it.feed(registration(BASE_NS, RegistrationState.State.STATE_REGISTERED_HOME)) }

    @Test
    fun `the analyzer has no timer and a tick changes nothing`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), BASE_NS)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), BASE_NS)).isNull()

        val lane = watched(Lane(analyzer))
        lane.feed(sib(start, "SIB4"), serving(start + SECOND_NS))
        val state = lane.stateBytes()
        assertThat(analyzer.nextDeadlineNs(state, start)).isNull()
        assertThat(analyzer.onTick(simContext(), state, start + 100 * SECOND_NS).state).isEqualTo(state)
        assertThat(analyzer.onTick(simContext(), state, start + 100 * SECOND_NS).findings).isEmpty()
    }

    @Test
    fun `framework cell polls never give a finding on any network type`() {
        for (type in listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA)) {
            val lane = watched(towerLane(netType = type))
            // A serving record without neighbours is what a phone that reports no neighbours gives.
            for (i in 0 until 6) lane.feed(serving(start + i * 10 * SECOND_NS, netType = type))
            // A poll with neighbours is not read either: only decoded blocks count.
            for (i in 0 until 3) {
                val at = start + (70 + i * 10) * SECOND_NS
                lane.feed(
                    serving(at, neighbours = 2, cellId = SERVING + 1 + i, netType = type),
                    neighbour(at, OTHER_TAC, type),
                    neighbour(at, OTHER_TAC + 1, type),
                )
            }
            lane.tick(start + 120 * SECOND_NS)
            assertWithMessage(type.name).that(lane.findings).isEmpty()
        }
    }

    @Test
    fun `the only reason is the empty neighbour list and the area code reason is gone`() {
        assertThat(analyzer.descriptor.signals.map { it.key }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(assetDescriptor("lonesome-cell").signals.map { it.key }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `an empty SIB4 and an empty SIB5 of the serving cell are a weak finding`() {
        val lane = watched(towerLane())
        val four = sib(start, "SIB4")
        val five = sib(start + 5 * SECOND_NS, "SIB5")
        assertThat(lane.feed(four)).isEmpty()
        val finding = lane.feed(five).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactly(four.seq, five.seq).inOrder()
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_MEDIUM)
        // The finding names the serving cell that the framework reports.
        assertThat(finding.cellKey).isEqualTo(key(SERVING))

        // A block with carriers, or an incomplete chain, gives nothing.
        val full = watched(towerLane())
        full.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", count = 2))
        val partial = watched(towerLane())
        partial.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", complete = false))
        assertThat(full.findings + partial.findings).isEmpty()

        // Blocks of high confidence give a finding of high confidence.
        val high = watched(towerLane())
        high.feed(*emptyBlocks(start, confidence = Confidence.CONFIDENCE_HIGH))
        assertThat(high.findings.single().confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
    }

    @Test
    fun `a block of another network type that lists a neighbour ends the check`() {
        // SIB6 (UTRA), SIB7 (GERAN) and SIB24 (NR) list towers of other network types. The order of
        // the blocks does not matter.
        for (other in listOf("SIB6", "SIB7", "SIB24")) {
            val before = watched(towerLane())
            before.feed(sib(start, other, count = 2), sib(start + SECOND_NS, "SIB4"), sib(start + 2 * SECOND_NS, "SIB5"))
            assertWithMessage("$other first").that(before.findings).isEmpty()

            val after = watched(towerLane())
            after.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5"))
            assertWithMessage("$other after").that(after.findings).hasSize(1)
            // The block of the other type comes later: the tower was reported on what was known, and
            // the finding stays. Nothing else is reported.
            after.feed(sib(start + 2 * SECOND_NS, other, count = 2))
            assertWithMessage("$other after").that(after.findings).hasSize(1)
        }

        // A SIB6 that lists no carrier (a count of zero) is no neighbour.
        val none = watched(towerLane())
        none.feed(sib(start, "SIB6"), sib(start + SECOND_NS, "SIB4"), sib(start + 2 * SECOND_NS, "SIB5"))
        assertThat(none.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)

        // A SIB5 that lists carriers is a neighbour list of its own, and so is a SIB4 that lists cells.
        val five = watched(towerLane())
        five.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", count = 7))
        assertThat(five.findings).isEmpty()
        val four = watched(towerLane())
        four.feed(sib(start, "SIB4", count = 3), sib(start + SECOND_NS, "SIB5"))
        assertThat(four.findings).isEmpty()
    }

    @Test
    fun `the area codes of the neighbours are not compared`() {
        // A block that lists neighbours of another area is a block with neighbours: no finding.
        val lane = watched(towerLane())
        lane.feed(sib(start, "SIB4", tacs = listOf(OTHER_TAC, OTHER_TAC + 1)), sib(start + SECOND_NS, "SIB5"))
        assertThat(lane.findings).isEmpty()

        // The same with the area code of the serving cell unknown or reserved.
        for (tac in listOf(0, Int.MAX_VALUE, 0xFFFE)) {
            val odd = watched(towerLane(tac = tac))
            odd.feed(
                sib(start, "SIB4", tacs = listOf(OTHER_TAC), cellTac = tac),
                sib(start + SECOND_NS, "SIB5", tacs = listOf(Int.MAX_VALUE, 0xFFFE, 0), count = 3, cellTac = tac),
            )
            assertWithMessage("tac $tac").that(odd.findings).isEmpty()
        }

        // Empty blocks with a reserved area code of the serving cell are still empty: one finding.
        val reserved = watched(towerLane(tac = Int.MAX_VALUE))
        reserved.feed(sib(start, "SIB4", cellTac = Int.MAX_VALUE), sib(start + SECOND_NS, "SIB5", cellTac = Int.MAX_VALUE))
        assertThat(reserved.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `the reported cells are a bounded set, so two cells in turn report once each`() {
        val lane = watched(towerLane())
        // Cell A, cell B, cell A again, cell B again: two findings, not four.
        lane.feed(*lonesomeTower(start, cellId = SERVING))
        lane.feed(*lonesomeTower(start + 10 * SECOND_NS, cellId = SERVING + 1))
        lane.feed(*lonesomeTower(start + 20 * SECOND_NS, cellId = SERVING))
        lane.feed(*lonesomeTower(start + 30 * SECOND_NS, cellId = SERVING + 1))
        assertThat(lane.findings.map { it.cellKey?.cell_id }).containsExactly(SERVING, SERVING + 1).inOrder()

        // Past the bound the oldest cell is forgotten and the set never grows over the bound.
        val many = watched(towerLane())
        val cells = LonesomeCellState.MAX_REPORTED + 3
        for (i in 0 until cells) many.feed(*lonesomeTower(start + i * 10L * SECOND_NS, cellId = SERVING + i))
        assertThat(many.findings).hasSize(cells)
        assertThat(LonesomeCellState.decode(many.stateBytes()).sibReported).hasSize(LonesomeCellState.MAX_REPORTED)
        many.feed(*lonesomeTower(start + (cells + 1) * 10L * SECOND_NS, cellId = SERVING))
        assertThat(many.findings).hasSize(cells + 1)
    }

    @Test
    fun `a block older than the window never pairs with a new one`() {
        val lane = watched(towerLane())
        // SIB4 alone is not enough.
        assertThat(lane.feed(sib(start, "SIB4"))).isEmpty()
        // SIB5 after the window of ten minutes: the older SIB4 is gone.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS, "SIB5"))).isEmpty()
        // A new SIB4 within the window completes the pair.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS + SECOND_NS, "SIB4")).map { it.reason })
            .containsExactly(LonesomeCellAnalyzer.REASON_SIB)
        // A second pair of the same cell is not reported again, and a second cell reports on its own.
        assertThat(lane.feed(sib(start + 12 * 60 * SECOND_NS, "SIB4"), sib(start + 12 * 60 * SECOND_NS + SECOND_NS, "SIB5"))).isEmpty()
        val other = lane.feed(*lonesomeTower(start + 13 * 60 * SECOND_NS, cellId = SERVING + 1))
        assertThat(other.map { it.cellKey?.cell_id }).containsExactly(SERVING + 1)

        // A list that is older than the window does not end the check for a later pair of empty blocks.
        val stale = watched(towerLane())
        stale.feed(sib(start, "SIB6", count = 1))
        val found = stale.feed(sib(start + 11 * 60 * SECOND_NS, "SIB4"), sib(start + 11 * 60 * SECOND_NS + SECOND_NS, "SIB5"))
        assertThat(found.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)

        // The framework reports the serving cell after the window of its blocks: nothing.
        val late = watched(unknownLane())
        late.feed(*emptyBlocks(start))
        assertThat(late.feed(serving(start + 11 * 60 * SECOND_NS))).isEmpty()
    }

    @Test
    fun `an own change or an unknown own-change state gives nothing`() {
        // After the revert and the window, the check reports.
        val reverted = watched(towerLane())
        reverted.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED), enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_REVERTED))
        assertThat(reverted.feed(*emptyBlocks(start))).hasSize(1)

        // An open transaction, and an enforcement event within two minutes.
        val open = watched(towerLane())
        open.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_BEGIN))
        open.feed(*emptyBlocks(start))
        assertThat(open.findings).isEmpty()
        val recent = watched(towerLane())
        recent.feed(enforcement(start - 30 * SECOND_NS, EnforcementEvent.Phase.PHASE_ABORTED))
        recent.feed(*emptyBlocks(start))
        assertThat(recent.findings).isEmpty()

        // Watched for less than two minutes.
        val young = towerLane()
        young.feed(*emptyBlocks(BASE_NS + 10 * SECOND_NS))
        assertThat(young.findings).isEmpty()
    }

    @Test
    fun `a lasting network-type lock or another lasting change never silences the check`() {
        for (type in listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM)) {
            for (action in listOf("block_2g", "block_3g", "network_hint_policy", "avoid_suspect_cell", "telemetry_firewall")) {
                val lane = watched(towerLane(netType = type))
                lane.feed(
                    enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_BEGIN, action = action),
                    enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED, action = action),
                )
                assertWithMessage("$type $action").that(lane.feed(*emptyBlocks(start, netType = type)).map { it.reason })
                    .containsExactly(LonesomeCellAnalyzer.REASON_SIB)
            }
        }
    }

    @Test
    fun `framework cell polls between SIB records do not repeat the SIB finding`() {
        val lane = watched(towerLane())
        lane.feed(sib(start, "SIB4"), sib(start + 5 * SECOND_NS, "SIB5"))
        lane.feed(serving(start + 10 * SECOND_NS, neighbours = 2, cellId = SERVING + 1))
        lane.feed(sib(start + 20 * SECOND_NS, "SIB4"), serving(start + 30 * SECOND_NS, neighbours = 2, cellId = SERVING + 1))
        lane.feed(sib(start + 40 * SECOND_NS, "SIB5"))
        assertThat(lane.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `an emergency call gives nothing`() {
        assertThat(analyzer.descriptor.quietDuringEmergencyCall).isTrue()
        val ctx = towerLane(emergencyCall = true)
        watched(ctx).feed(*emptyBlocks(start))
        assertThat(ctx.findings).isEmpty()
    }

    @Test
    fun `a loss of service silences the first minute, a low-confidence block and the other SIM give nothing`() {
        // The modem has measured no neighbours in the first minute after the link broke.
        val lost = watched(towerLane())
        lost.feed(registration(start, RegistrationState.State.STATE_SEARCHING))
        lost.feed(*emptyBlocks(start + 30 * SECOND_NS))
        assertThat(lost.findings).isEmpty()
        // After the settle time the blocks of another serving cell report.
        assertThat(lost.feed(*lonesomeTower(start + 100 * SECOND_NS, cellId = SERVING + 1))).hasSize(1)

        // A monitoring gap breaks the link in the same way.
        val gap = watched(towerLane())
        gap.feed(base(start, sim = -1).copy(monitoring_gap = MonitoringGap()))
        gap.feed(*emptyBlocks(start + 30 * SECOND_NS))
        assertThat(gap.findings).isEmpty()

        val low = watched(towerLane())
        low.feed(*emptyBlocks(start, confidence = Confidence.CONFIDENCE_LOW))
        assertThat(low.findings).isEmpty()
        // A block of low confidence that reaches the analyzer is dropped by the analyzer itself.
        val quietLow = analyzer.onEvent(
            emptyBlocks(start, confidence = Confidence.CONFIDENCE_LOW).first(),
            servingContext(key(SERVING)),
            LonesomeCellState(firstEventNs = BASE_NS).encode(),
            start,
        )
        assertThat(quietLow.findings).isEmpty()
        assertThat(LonesomeCellState.decode(quietLow.state).sibs).isEmpty()

        // Blocks of the other SIM never count for this SIM.
        val other = watched(towerLane())
        other.feed(sib(start, "SIB4", sim = 1), sib(start + SECOND_NS, "SIB5", sim = 1))
        assertThat(other.findings).isEmpty()
        // Also when they reach the analyzer of this SIM, 2G blocks too.
        var state = LonesomeCellState(firstEventNs = BASE_NS).encode()
        for (event in listOf(sib(start, "SIB4", sim = 1), block2g(start, "si2", sim = 1))) {
            state = analyzer.onEvent(event, servingContext(key(SERVING)), state, start).state
        }
        assertThat(LonesomeCellState.decode(state).sibs).isEmpty()
    }

    @Test
    fun `empty 2G blocks of the serving tower are a finding, a listed neighbour block ends the check`() {
        val gsm = NetType.NET_TYPE_GSM
        val empty = watched(towerLane(netType = gsm))
        val si2 = block2g(start, "si2")
        val own = si3(start + SECOND_NS)
        // The SI2 alone is not enough: the SI3 of the serving tower says what more it announces.
        assertThat(empty.feed(si2)).isEmpty()
        val found = empty.feed(own).single()
        assertThat(found.reason).isEqualTo(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(found.evidenceSeqs).containsExactly(si2.seq, own.seq).inOrder()
        assertThat(found.cellKey).isEqualTo(key(SERVING, netType = gsm))

        // SI2bis that lists a neighbour shows the cell is not alone, in either order.
        val listed = watched(towerLane(netType = gsm))
        listed.feed(block2g(start, "si2bis", count = 2), block2g(start + SECOND_NS, "si2"), si3(start + 2 * SECOND_NS))
        assertThat(listed.findings).isEmpty()
        val after = watched(towerLane(netType = gsm))
        after.feed(block2g(start, "si2", confidence = Confidence.CONFIDENCE_LOW), block2g(start + SECOND_NS, "si2ter", count = 1), si3(start + 2 * SECOND_NS))
        assertThat(after.findings).isEmpty()

        // SI2quater lists the neighbours of another network type (UTRAN and E-UTRAN): not alone.
        val quater = watched(towerLane(netType = gsm))
        quater.feed(block2g(start, "si2quater", count = 1), block2g(start + SECOND_NS, "si2"), si3(start + 2 * SECOND_NS))
        assertThat(quater.findings).isEmpty()

        // An SI2 whose list is only a part of the BA list is unknown, not empty.
        val incomplete = watched(towerLane(netType = gsm))
        incomplete.feed(block2g(start, "si2", complete = false), si3(start + SECOND_NS))
        assertThat(incomplete.findings).isEmpty()
        // An SI2bis of the same read that completes the list makes it empty.
        assertThat(incomplete.feed(block2g(start + 2 * SECOND_NS, "si2bis")).map { it.reason })
            .containsExactly(LonesomeCellAnalyzer.REASON_SIB)

        // The LTE block names do not apply to a 2G cell, and the 2G names do not apply to an LTE cell.
        val wrong = watched(towerLane(netType = gsm))
        wrong.feed(
            sib(start, "SIB4", netType = gsm),
            sib(start + SECOND_NS, "SIB5", netType = gsm),
            sib(start + 2 * SECOND_NS, "SI2", cellId = SERVING + 3),
            si3(start + 3 * SECOND_NS),
        )
        assertThat(wrong.findings).isEmpty()
    }

    @Test
    fun `on 2G only the SI3 of the serving tower read with the SI2 counts`() {
        val gsm = NetType.NET_TYPE_GSM
        // The SI3 of a neighbour that announces nothing more never completes the chain.
        val neighbourOnly = watched(towerLane(netType = gsm))
        neighbourOnly.feed(block2g(start, "si2"), si3(start + SECOND_NS, cellId = NEIGHBOUR))
        assertThat(neighbourOnly.findings).isEmpty()

        // The serving tower announces SI2ter or SI2quater: unknown, also with a neighbour SI3 that
        // announces nothing more.
        val announces = watched(towerLane(netType = gsm))
        announces.feed(block2g(start, "si2"), si3(start + SECOND_NS, more = true), si3(start + 2 * SECOND_NS, cellId = NEIGHBOUR))
        assertThat(announces.findings).isEmpty()

        // A neighbour SI3 between the SI2 and the SI3 of the serving tower changes nothing.
        val between = watched(towerLane(netType = gsm))
        val si2 = block2g(start, "si2")
        val other = si3(start + SECOND_NS / 2, cellId = NEIGHBOUR, more = true)
        val own = si3(start + SECOND_NS)
        val found = between.feed(si2, other, own).single()
        assertThat(found.evidenceSeqs).containsExactly(si2.seq, own.seq).inOrder()
        assertThat(found.cellKey?.cell_id).isEqualTo(SERVING)

        // The SI3 can come before the SI2.
        val first = watched(towerLane(netType = gsm))
        assertThat(first.feed(si3(start), block2g(start + SECOND_NS, "si2"))).hasSize(1)

        // An SI3 of the serving tower from another read (more than the camp read time away) does
        // not count.
        val far = watched(towerLane(netType = gsm))
        far.feed(block2g(start, "si2"), si3(start + LonesomeCellAnalyzer.CAMP_READ_NS + SECOND_NS))
        assertThat(far.findings).isEmpty()
    }

    @Test
    fun `the check runs again when the framework reports the serving tower after the blocks`() {
        // LTE: the blocks come at the camp, the framework reports the cell later.
        val lte = watched(unknownLane())
        val blocks = emptyBlocks(start)
        assertThat(lte.feed(*blocks)).isEmpty()
        val report = serving(start + 20 * SECOND_NS)
        val found = lte.feed(report).single()
        assertThat(found.evidenceSeqs).containsExactly(blocks[0].seq, blocks[1].seq).inOrder()
        assertThat(found.tsElapsedNs).isEqualTo(report.ts_elapsed_ns)
        assertThat(found.cellKey).isEqualTo(key(SERVING))

        // The blocks of a neighbour tower never count while another tower serves. When the
        // framework reports that tower as the serving tower within the window, it reports.
        val moved = watched(towerLane())
        moved.feed(*emptyBlocks(start, cellId = NEIGHBOUR))
        assertThat(moved.findings).isEmpty()
        assertThat(moved.feed(serving(start + 60 * SECOND_NS, cellId = NEIGHBOUR)).map { it.cellKey?.cell_id }).containsExactly(NEIGHBOUR)

        // 2G: the SI2 and the SI3 come before the framework reports the cell.
        val gsm = NetType.NET_TYPE_GSM
        val late = watched(unknownLane())
        assertThat(late.feed(*emptyBlocks(start, netType = gsm))).isEmpty()
        assertThat(late.feed(serving(start + 30 * SECOND_NS, netType = gsm))).hasSize(1)

        // The framework still reports the old cell at the SI2 and the new cell after it.
        val lag = watched(towerLane(cellId = OLD, netType = gsm))
        assertThat(lag.feed(*emptyBlocks(start, netType = gsm))).isEmpty()
        assertThat(lag.feed(serving(start + 30 * SECOND_NS, netType = gsm)).map { it.cellKey?.cell_id }).containsExactly(SERVING)

        // A third serving cell after the SI2 makes the owner of the SI2 unclear: nothing.
        val unclear = watched(towerLane(cellId = OLD, netType = gsm))
        unclear.feed(*emptyBlocks(start, netType = gsm))
        unclear.feed(serving(start + 20 * SECOND_NS, cellId = NEIGHBOUR, netType = gsm), serving(start + 40 * SECOND_NS, netType = gsm))
        assertThat(unclear.findings).isEmpty()
    }

    @Test
    fun `an unknown serving tower gives nothing and the identity is compared as numbers`() {
        // No serving cell, or one with no network code.
        val unknown = watched(unknownLane())
        unknown.feed(*emptyBlocks(start), *emptyBlocks(start, netType = NetType.NET_TYPE_GSM))
        assertThat(unknown.findings).isEmpty()
        val noCode = watched(Lane(analyzer, context = servingContext(key(SERVING).copy(mcc = "")), followServingCell = true))
        noCode.feed(*emptyBlocks(start))
        assertThat(noCode.findings).isEmpty()

        // The MNC as a number, another physical cell ID and channel: the same tower.
        val other = key(SERVING).copy(mnc = "001", pci = 99, arfcn = 7)
        val same = watched(Lane(analyzer, context = servingContext(other), followServingCell = true))
        assertThat(same.feed(*emptyBlocks(start)).map { it.cellKey }).containsExactly(other)

        // Another area code, cell identity or network type: another tower.
        for (tower in listOf(key(SERVING, tac = OTHER_TAC), key(SERVING + 1), key(SERVING, netType = NetType.NET_TYPE_GSM))) {
            val lane = watched(Lane(analyzer, context = servingContext(tower), followServingCell = true))
            lane.feed(*emptyBlocks(start))
            assertWithMessage("$tower").that(lane.findings).isEmpty()
        }
    }

    @Test
    fun `no SIB block of a 5G cell gives a finding`() {
        for (type in listOf(NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA)) {
            val lane = watched(towerLane(netType = type))
            lane.feed(
                sib(start, "SIB4", netType = type),
                sib(start + SECOND_NS, "SIB5", netType = type),
                sib(start + 2 * SECOND_NS, "SI2", netType = type),
            )
            assertWithMessage(type.name).that(lane.findings).isEmpty()
        }
    }

    @Test
    fun `a priority record that names no tower is ignored`() {
        // The decoder gives SIB6 and SIB7 records with only the channel and the physical cell ID when
        // it has no SIB1 of the tower. They carry no network code and no cell identity.
        val partial = CellKey(net_type = NetType.NET_TYPE_LTE, pci = 17, arfcn = 1300)
        val lane = watched(towerLane())
        lane.feed(
            base(start, confidence = Confidence.CONFIDENCE_MEDIUM).copy(system_info_observed = SystemInfoObserved(sib = "sib6", cell = partial)),
            base(start + SECOND_NS, confidence = Confidence.CONFIDENCE_MEDIUM).copy(system_info_observed = SystemInfoObserved(sib = "sib7", cell = partial)),
            base(start + 2 * SECOND_NS, confidence = Confidence.CONFIDENCE_MEDIUM).copy(system_info_observed = SystemInfoObserved(sib = "sib4", cell = partial, chain_complete = true)),
            base(start + 3 * SECOND_NS, confidence = Confidence.CONFIDENCE_MEDIUM).copy(system_info_observed = SystemInfoObserved(sib = "sib5", cell = partial, chain_complete = true)),
        )
        assertThat(lane.findings).isEmpty()
        assertThat(LonesomeCellState.decode(lane.stateBytes()).sibs).isEmpty()
    }

    @Test
    fun `the block names of the bridge are read in lower case`() {
        // The bridge names its blocks sib4, sib5, sib6, sib7, sib24, si2, si2bis, si2ter, si2quater and si3.
        val lane = watched(towerLane())
        lane.feed(sib(start, "sib24", count = 1), sib(start + SECOND_NS, "sib4"), sib(start + 2 * SECOND_NS, "sib5"))
        assertThat(lane.findings).isEmpty()
        val empty = watched(towerLane())
        empty.feed(sib(start, "sib4"), sib(start + SECOND_NS, "sib5"))
        assertThat(empty.findings).hasSize(1)
        val gsm = watched(towerLane(netType = NetType.NET_TYPE_GSM))
        gsm.feed(block2g(start, "SI2"), si3(start + SECOND_NS).let { it.copy(system_info_observed = it.system_info_observed?.copy(sib = "SI3")) })
        assertThat(gsm.findings).hasSize(1)
    }

    @Test
    fun `the state survives a checkpoint and a broken state never throws`() {
        val lane = watched(towerLane())
        lane.feed(serving(start, neighbours = 1), neighbour(start, OTHER_TAC), sib(start, "SIB5", count = 2))
        val bytes = lane.stateBytes()
        assertThat(LonesomeCellState.decode(bytes).encode()).isEqualTo(bytes)
        assertThat(LonesomeCellState.decode(bytes).sibs.single().empty).isFalse()

        // The 2G blocks, the SI3 records and the serving cell trail come back too.
        val gsm = watched(towerLane(netType = NetType.NET_TYPE_GSM))
        gsm.feed(block2g(start, "si2", count = 1), si3(start + SECOND_NS, cellId = NEIGHBOUR, more = true))
        val gsmBytes = gsm.stateBytes()
        val back = LonesomeCellState.decode(gsmBytes)
        assertThat(back.encode()).isEqualTo(gsmBytes)
        assertThat(back.sibs.single().cell).isEqualTo(LonesomeCellAnalyzer.SERVING_2G)
        assertThat(back.si3s.single().announcesMore).isTrue()
        assertThat(back.servingTrail.single().cellId).isEqualTo(SERVING)

        val random = Random(3)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 160))
            analyzer.onEvent(serving(start), simContext(), junk, start)
            analyzer.onTick(simContext(), junk, start)
        }
        assertThat(LonesomeCellState.decode(byteArrayOf(1, 0))).isEqualTo(LonesomeCellState())

        // Many cells in a short time stay bounded.
        val crowded = watched(towerLane())
        for (i in 0 until 3 * LonesomeCellState.MAX_SIBS) crowded.feed(sib(start + i * SECOND_NS, "SIB4", count = 1, cellId = SERVING + i))
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).sibs.size).isEqualTo(LonesomeCellState.MAX_SIBS)
        for (i in 0 until 3 * LonesomeCellState.MAX_SI3S) crowded.feed(si3(start + i * SECOND_NS, cellId = SERVING + i))
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).si3s.size).isEqualTo(LonesomeCellState.MAX_SI3S)
        for (i in 0 until 3 * LonesomeCellState.MAX_TRAIL) crowded.feed(serving(start + i * SECOND_NS, cellId = SERVING + i))
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).servingTrail.size).isAtMost(LonesomeCellState.MAX_TRAIL)
    }

    private fun writeCell(out: DataOutputStream, c: CellId) {
        out.writeInt(c.netType)
        out.writeUTF(c.mcc)
        out.writeUTF(c.mnc)
        out.writeLong(c.tac)
        out.writeLong(c.cellId)
        out.writeInt(c.pci)
        out.writeInt(c.arfcn)
    }

    @Test
    fun `a state of the version before the area code check was removed is still read`() {
        val cellA = CellId(NetType.NET_TYPE_LTE.value, "001", "01", SERVING_TAC.toLong(), SERVING, 17, 1300)
        val cellB = cellA.copy(cellId = SERVING + 1)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(6)
            out.writeLong(11L) // first event
            out.writeLong(12L) // last own change
            out.writeInt(1)
            out.writeLong(13L) // open transaction
            out.writeInt(1)
            out.writeLong(14L) // lasting lock
            out.writeInt(1)
            writeCell(out, cellA) // reported by the area code check
            out.writeInt(2)
            for ((index, c) in listOf(cellA, cellB).withIndex()) {
                out.writeByte(4)
                writeCell(out, c)
                out.writeLong(100L + index)
                out.writeLong(200L + index)
                out.writeBoolean(index == 0)
                out.writeInt(1)
                out.writeLong(4700L) // area code of the block
            }
            out.writeLong(15L) // reset
            out.writeInt(2)
            writeCell(out, cellB)
            writeCell(out, cellA)
        }
        val state = LonesomeCellState.decode(bytes.toByteArray())
        assertThat(state).isEqualTo(
            LonesomeCellState(
                firstEventNs = 11L,
                lastOwnChangeNs = 12L,
                openTxns = listOf(13L),
                sibs = listOf(SibSeen(4, cellA, 100L, 200L, true), SibSeen(4, cellB, 101L, 201L, false)),
                resetAtNs = 15L,
                sibReported = listOf(cellB, cellA),
            ),
        )
        // The new layout is written back, and it reads again.
        assertThat(LonesomeCellState.decode(state.encode())).isEqualTo(state)
        // A version 6 state with bytes left over is refused.
        assertThat(LonesomeCellState.decode(bytes.toByteArray() + byteArrayOf(0))).isEqualTo(LonesomeCellState())
    }

    @Test
    fun `a state of the version before the serving cell check is still read`() {
        val cellA = CellId(NetType.NET_TYPE_LTE.value, "001", "01", SERVING_TAC.toLong(), SERVING, 17, 1300)
        val cellB = cellA.copy(cellId = SERVING + 1)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(7)
            out.writeLong(11L) // first event
            out.writeLong(12L) // last own change
            out.writeInt(1)
            out.writeLong(13L) // open transaction
            out.writeInt(1)
            out.writeByte(4)
            writeCell(out, cellA)
            out.writeLong(100L)
            out.writeLong(200L)
            out.writeBoolean(true)
            out.writeLong(15L) // reset
            out.writeInt(2)
            writeCell(out, cellB)
            writeCell(out, cellA)
        }
        val state = LonesomeCellState.decode(bytes.toByteArray())
        assertThat(state).isEqualTo(
            LonesomeCellState(
                firstEventNs = 11L,
                lastOwnChangeNs = 12L,
                openTxns = listOf(13L),
                sibs = listOf(SibSeen(4, cellA, 100L, 200L, true)),
                resetAtNs = 15L,
                sibReported = listOf(cellB, cellA),
            ),
        )
        assertThat(LonesomeCellState.decode(state.encode())).isEqualTo(state)
        assertThat(LonesomeCellState.decode(bytes.toByteArray() + byteArrayOf(0))).isEqualTo(LonesomeCellState())
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = assetDescriptor("lonesome-cell")
        val own = analyzer.descriptor
        assertThat(own.id).isEqualTo(asset.id)
        assertThat(own.version).isEqualTo(asset.version)
        assertThat(own.implementation).isEqualTo(asset.implementation)
        assertThat(own.requires).isEqualTo(asset.requires)
        assertThat(own.optional).isEqualTo(asset.optional)
        assertThat(own.consumes).isEqualTo(asset.consumes)
        assertThat(own.minConfidence).isEqualTo(asset.minConfidence)
        assertThat(own.gates).isEqualTo(asset.gates)
        assertThat(own.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
            .isEqualTo(asset.signals.map { Triple(it.key, it.raw, it.resolvedClass) })
        assertThat(own.tiers).isEqualTo(asset.tiers)
        assertThat(asset.version).isEqualTo(LonesomeCellAnalyzer.VERSION)
        assertThat(own.changelog.map { it.version }).isEqualTo(asset.changelog.map { it.version })
        assertThat(own.changelog.last().version).isEqualTo(LonesomeCellAnalyzer.VERSION)
        // The analyzer reads decoded system information. It reads the serving cell records only to
        // run the check again when the framework reports the serving cell; their neighbour data is
        // not read (see the framework cell poll test).
        assertThat(asset.consumes).contains("SystemInfoObserved")
        assertThat(asset.consumes).contains("CellObserved")
    }

    @Test
    fun `a missing required capability blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("lonesome-cell")
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.sib.content") to Availability(AvailabilityStatus.UNAVAILABLE, "no_source", null, AvailabilityConfidence.PROBED),
                CapabilityId("ctx.enforcement.own_net_type_change") to Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED),
            ),
            reachableConfidence = mapOf("SystemInfoObserved" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(CapabilityId("obs.sib.content") to setOf("SystemInfoObserved")),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs).map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("lonesome_cell_unavailable_")
    }

    @Test
    fun `the analyzer requires decoded system information and not the framework neighbour list`() {
        val asset = assetDescriptor("lonesome-cell")
        val own = analyzer.descriptor
        for (descriptor in listOf(own, asset)) {
            assertThat(descriptor.requires.all)
                .containsExactly(CapabilityId("obs.sib.content"), CapabilityId("ctx.enforcement.own_net_type_change"))
            assertThat(descriptor.optional).isEmpty()
        }
        assertThat(analyzer.meta.requires)
            .containsExactly(CapabilityId("obs.sib.content"), CapabilityId("ctx.enforcement.own_net_type_change"))
    }

    @Test
    fun `a phone with every required capability and decoded system information has no blocker`() {
        val asset = assetDescriptor("lonesome-cell")
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.sib.content") to Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED),
                CapabilityId("ctx.enforcement.own_net_type_change") to Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED),
            ),
            reachableConfidence = mapOf("SystemInfoObserved" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(
                CapabilityId("obs.sib.content") to setOf("SystemInfoObserved"),
                CapabilityId("ctx.enforcement.own_net_type_change") to setOf("EnforcementEvent"),
            ),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs)).isEmpty()
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(LonesomeCellAnalyzer.ID))
        assertThat(all.size).isAtLeast(20)
        for (fixture in all) {
            // The context stage of the app follows the serving cell records of the fixture.
            val found = laneFor(analyzer, fixture, followServingCell = true).feedAll(fixture.events.events)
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
                assertWithMessage("$name SIM $sim").that(Lane(analyzer, sim, followServingCell = true).feedAll(events)).isEmpty()
            }
        }
    }

    private companion object {
        const val SERVING = 0x3001L
        const val NEIGHBOUR = 0x3101L
        const val OLD = 0x3201L
        const val SERVING_TAC = 4660
        const val OTHER_TAC = 4700
    }
}
