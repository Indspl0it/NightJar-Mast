package dev.nightjar.mast.detection.analyzers.lonesome_cell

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

    /**
     * The blocks of a tower that lists no neighbour at [atNs]: an empty SIB4 and an empty SIB5 on
     * LTE, an empty SI2 on 2G. The last block completes the proof.
     */
    private fun emptyBlocks(
        atNs: Long,
        cellId: Long = SERVING,
        netType: NetType = NetType.NET_TYPE_LTE,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ): Array<NormalizedEvent> = if (netType == NetType.NET_TYPE_GSM) {
        arrayOf(sib(atNs, "SI2", netType = netType, cellId = cellId, confidence = confidence))
    } else {
        arrayOf(
            sib(atNs, "SIB4", netType = netType, cellId = cellId, confidence = confidence),
            sib(atNs + SECOND_NS, "SIB5", netType = netType, cellId = cellId, confidence = confidence),
        )
    }

    private fun enforcement(atNs: Long, phase: EnforcementEvent.Phase, txn: Long = 3L, action: String = "block_3g") = base(atNs, sim = -1).copy(
        enforcement_event = EnforcementEvent(feature_id = action, action_id = action, txn_id = txn, phase = phase),
    )

    private fun registration(atNs: Long, state: RegistrationState.State) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        registration_state = RegistrationState(state = state, net_type = NetType.NET_TYPE_LTE, plmn_mcc = "001", plmn_mnc = "01", sim_present = true),
    )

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
            val lane = watched(Lane(analyzer))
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
        val lane = watched(Lane(analyzer))
        val four = sib(start, "SIB4")
        val five = sib(start + 5 * SECOND_NS, "SIB5")
        assertThat(lane.feed(four)).isEmpty()
        val finding = lane.feed(five).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactly(four.seq, five.seq).inOrder()

        // A block with carriers, or an incomplete chain, gives nothing.
        val full = watched(Lane(analyzer))
        full.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", count = 2))
        val partial = watched(Lane(analyzer))
        partial.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", complete = false))
        assertThat(full.findings + partial.findings).isEmpty()
    }

    @Test
    fun `a block of another network type that lists a neighbour ends the check`() {
        // SIB6 (UTRA), SIB7 (GERAN) and SIB24 (NR) list towers of other network types. The order of
        // the blocks does not matter.
        for (other in listOf("SIB6", "SIB7", "SIB24")) {
            val before = watched(Lane(analyzer))
            before.feed(sib(start, other, count = 2), sib(start + SECOND_NS, "SIB4"), sib(start + 2 * SECOND_NS, "SIB5"))
            assertWithMessage("$other first").that(before.findings).isEmpty()

            val after = watched(Lane(analyzer))
            after.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5"))
            assertWithMessage("$other after").that(after.findings).hasSize(1)
            // The block of the other type comes later: the tower was reported on what was known, and
            // the finding stays. Nothing else is reported.
            after.feed(sib(start + 2 * SECOND_NS, other, count = 2))
            assertWithMessage("$other after").that(after.findings).hasSize(1)
        }

        // A SIB6 that lists no carrier (a count of zero) is no neighbour.
        val none = watched(Lane(analyzer))
        none.feed(sib(start, "SIB6"), sib(start + SECOND_NS, "SIB4"), sib(start + 2 * SECOND_NS, "SIB5"))
        assertThat(none.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)

        // A SIB5 that lists carriers is a neighbour list of its own, and so is a SIB4 that lists cells.
        val five = watched(Lane(analyzer))
        five.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", count = 7))
        assertThat(five.findings).isEmpty()
        val four = watched(Lane(analyzer))
        four.feed(sib(start, "SIB4", count = 3), sib(start + SECOND_NS, "SIB5"))
        assertThat(four.findings).isEmpty()
    }

    @Test
    fun `the area codes of the neighbours are not compared`() {
        // A block that lists neighbours of another area is a block with neighbours: no finding.
        val lane = watched(Lane(analyzer))
        lane.feed(sib(start, "SIB4", tacs = listOf(OTHER_TAC, OTHER_TAC + 1)), sib(start + SECOND_NS, "SIB5"))
        assertThat(lane.findings).isEmpty()

        // The same with the area code of the serving cell unknown or reserved.
        for (tac in listOf(0, Int.MAX_VALUE, 0xFFFE)) {
            val odd = watched(Lane(analyzer))
            odd.feed(
                sib(start, "SIB4", tacs = listOf(OTHER_TAC), cellTac = tac),
                sib(start + SECOND_NS, "SIB5", tacs = listOf(Int.MAX_VALUE, 0xFFFE, 0), count = 3, cellTac = tac),
            )
            assertWithMessage("tac $tac").that(odd.findings).isEmpty()
        }

        // Empty blocks with a reserved area code of the serving cell are still empty: one finding.
        val reserved = watched(Lane(analyzer))
        reserved.feed(sib(start, "SIB4", cellTac = Int.MAX_VALUE), sib(start + SECOND_NS, "SIB5", cellTac = Int.MAX_VALUE))
        assertThat(reserved.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `the reported cells are a bounded set, so two cells in turn report once each`() {
        val lane = watched(Lane(analyzer))
        // Cell A, cell B, cell A again, cell B again: two findings, not four.
        lane.feed(*emptyBlocks(start, cellId = SERVING))
        lane.feed(*emptyBlocks(start + 10 * SECOND_NS, cellId = SERVING + 1))
        lane.feed(*emptyBlocks(start + 20 * SECOND_NS, cellId = SERVING))
        lane.feed(*emptyBlocks(start + 30 * SECOND_NS, cellId = SERVING + 1))
        assertThat(lane.findings.map { it.cellKey?.cell_id }).containsExactly(SERVING, SERVING + 1).inOrder()

        // Past the bound the oldest cell is forgotten and the set never grows over the bound.
        val many = watched(Lane(analyzer))
        val cells = LonesomeCellState.MAX_REPORTED + 3
        for (i in 0 until cells) many.feed(*emptyBlocks(start + i * 10L * SECOND_NS, cellId = SERVING + i))
        assertThat(many.findings).hasSize(cells)
        assertThat(LonesomeCellState.decode(many.stateBytes()).sibReported).hasSize(LonesomeCellState.MAX_REPORTED)
        many.feed(*emptyBlocks(start + (cells + 1) * 10L * SECOND_NS, cellId = SERVING))
        assertThat(many.findings).hasSize(cells + 1)
    }

    @Test
    fun `a block older than the window never pairs with a new one`() {
        val lane = watched(Lane(analyzer))
        // SIB4 alone is not enough.
        assertThat(lane.feed(sib(start, "SIB4"))).isEmpty()
        // SIB5 after the window of ten minutes: the older SIB4 is gone.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS, "SIB5"))).isEmpty()
        // A new SIB4 within the window completes the pair.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS + SECOND_NS, "SIB4")).map { it.reason })
            .containsExactly(LonesomeCellAnalyzer.REASON_SIB)
        // A second pair of the same cell is not reported again, and a second cell reports on its own.
        assertThat(lane.feed(sib(start + 12 * 60 * SECOND_NS, "SIB4"), sib(start + 12 * 60 * SECOND_NS + SECOND_NS, "SIB5"))).isEmpty()
        val other = lane.feed(
            sib(start + 13 * 60 * SECOND_NS, "SIB4", cellId = SERVING + 1),
            sib(start + 13 * 60 * SECOND_NS + SECOND_NS, "SIB5", cellId = SERVING + 1),
        )
        assertThat(other.map { it.cellKey?.cell_id }).containsExactly(SERVING + 1)

        // A list that is older than the window does not end the check for a later pair of empty blocks.
        val stale = watched(Lane(analyzer))
        stale.feed(sib(start, "SIB6", count = 1))
        val found = stale.feed(sib(start + 11 * 60 * SECOND_NS, "SIB4"), sib(start + 11 * 60 * SECOND_NS + SECOND_NS, "SIB5"))
        assertThat(found.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `an own change or an unknown own-change state gives nothing`() {
        // After the revert and the window, the check reports.
        val reverted = watched(Lane(analyzer))
        reverted.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED), enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_REVERTED))
        assertThat(reverted.feed(*emptyBlocks(start))).hasSize(1)

        // An open transaction, and an enforcement event within two minutes.
        val open = watched(Lane(analyzer))
        open.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_BEGIN))
        open.feed(*emptyBlocks(start))
        assertThat(open.findings).isEmpty()
        val recent = watched(Lane(analyzer))
        recent.feed(enforcement(start - 30 * SECOND_NS, EnforcementEvent.Phase.PHASE_ABORTED))
        recent.feed(*emptyBlocks(start))
        assertThat(recent.findings).isEmpty()

        // Watched for less than two minutes.
        val young = Lane(analyzer)
        young.feed(*emptyBlocks(BASE_NS + 10 * SECOND_NS))
        assertThat(young.findings).isEmpty()
    }

    @Test
    fun `a lasting network-type lock or another lasting change never silences the check`() {
        for (type in listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM)) {
            for (action in listOf("block_2g", "block_3g", "network_hint_policy", "avoid_suspect_cell", "telemetry_firewall")) {
                val lane = watched(Lane(analyzer))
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
        val lane = watched(Lane(analyzer))
        lane.feed(sib(start, "SIB4"), sib(start + 5 * SECOND_NS, "SIB5"))
        lane.feed(serving(start + 10 * SECOND_NS, neighbours = 2, cellId = SERVING + 1))
        lane.feed(sib(start + 20 * SECOND_NS, "SIB4"), serving(start + 30 * SECOND_NS, neighbours = 2, cellId = SERVING + 1))
        lane.feed(sib(start + 40 * SECOND_NS, "SIB5"))
        assertThat(lane.findings.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
    }

    @Test
    fun `an emergency call gives nothing`() {
        assertThat(analyzer.descriptor.quietDuringEmergencyCall).isTrue()
        val ctx = Lane(analyzer, emergencyCall = true)
        watched(ctx).feed(*emptyBlocks(start))
        assertThat(ctx.findings).isEmpty()
    }

    @Test
    fun `a loss of service silences the first minute, a low-confidence block and the other SIM give nothing`() {
        // The modem has measured no neighbours in the first minute after the link broke.
        val lost = watched(Lane(analyzer))
        lost.feed(registration(start, RegistrationState.State.STATE_SEARCHING))
        lost.feed(*emptyBlocks(start + 30 * SECOND_NS))
        assertThat(lost.findings).isEmpty()
        // After the settle time the same blocks report.
        assertThat(lost.feed(*emptyBlocks(start + 100 * SECOND_NS, cellId = SERVING + 1))).hasSize(1)

        // A monitoring gap breaks the link in the same way.
        val gap = watched(Lane(analyzer))
        gap.feed(base(start, sim = -1).copy(monitoring_gap = MonitoringGap()))
        gap.feed(*emptyBlocks(start + 30 * SECOND_NS))
        assertThat(gap.findings).isEmpty()

        val low = watched(Lane(analyzer))
        low.feed(*emptyBlocks(start, confidence = Confidence.CONFIDENCE_LOW))
        assertThat(low.findings).isEmpty()
        // A block of low confidence that reaches the analyzer is dropped by the analyzer itself.
        val quietLow = analyzer.onEvent(
            emptyBlocks(start, confidence = Confidence.CONFIDENCE_LOW).first(),
            simContext(),
            LonesomeCellState(firstEventNs = BASE_NS).encode(),
            start,
        )
        assertThat(quietLow.findings).isEmpty()

        // Blocks of the other SIM never count for this SIM.
        val other = watched(Lane(analyzer))
        other.feed(sib(start, "SIB4", sim = 1), sib(start + SECOND_NS, "SIB5", sim = 1))
        assertThat(other.findings).isEmpty()
    }

    @Test
    fun `empty SIB blocks of a 2G cell are a finding, a listed neighbour block ends the check`() {
        val gsm = NetType.NET_TYPE_GSM
        val empty = watched(Lane(analyzer))
        val si2 = sib(start, "SI2", netType = gsm)
        val found = empty.feed(si2).single()
        assertThat(found.reason).isEqualTo(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(found.evidenceSeqs).containsExactly(si2.seq)

        // SI2bis that lists a neighbour shows the cell is not alone, in either order.
        val listed = watched(Lane(analyzer))
        listed.feed(sib(start, "SI2bis", count = 2, netType = gsm), sib(start + SECOND_NS, "SI2", netType = gsm))
        assertThat(listed.findings).isEmpty()
        val after = watched(Lane(analyzer))
        after.feed(sib(start, "SI2", netType = gsm).copy(confidence = Confidence.CONFIDENCE_LOW), sib(start + SECOND_NS, "SI2ter", count = 1, netType = gsm))
        assertThat(after.findings).isEmpty()

        // SI2quater lists the neighbours of another network type (UTRAN and E-UTRAN): not alone.
        val quater = watched(Lane(analyzer))
        quater.feed(sib(start, "SI2quater", count = 1, netType = gsm), sib(start + SECOND_NS, "SI2", netType = gsm))
        assertThat(quater.findings).isEmpty()

        // An SI2 of an incomplete chain (SI2ter or SI2quater still to come) is unknown, not empty.
        val incomplete = watched(Lane(analyzer))
        incomplete.feed(sib(start, "SI2", netType = gsm, complete = false))
        assertThat(incomplete.findings).isEmpty()
        // The same SI2 later with a complete chain is empty.
        assertThat(incomplete.feed(sib(start + SECOND_NS, "SI2", netType = gsm)).map { it.reason })
            .containsExactly(LonesomeCellAnalyzer.REASON_SIB)

        // The LTE block names do not apply to a 2G cell, and the 2G names do not apply to an LTE cell.
        val wrong = watched(Lane(analyzer))
        wrong.feed(
            sib(start, "SIB4", netType = gsm),
            sib(start + SECOND_NS, "SIB5", netType = gsm),
            sib(start + 2 * SECOND_NS, "SI2", cellId = SERVING + 3),
        )
        assertThat(wrong.findings).isEmpty()
    }

    @Test
    fun `no SIB block of a 5G cell gives a finding`() {
        for (type in listOf(NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA)) {
            val lane = watched(Lane(analyzer))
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
        val lane = watched(Lane(analyzer))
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
        // The bridge names its blocks sib4, sib5, sib6, sib7, sib24, si2, si2bis, si2ter and si2quater.
        val lane = watched(Lane(analyzer))
        lane.feed(sib(start, "sib24", count = 1), sib(start + SECOND_NS, "sib4"), sib(start + 2 * SECOND_NS, "sib5"))
        assertThat(lane.findings).isEmpty()
        val empty = watched(Lane(analyzer))
        empty.feed(sib(start, "sib4"), sib(start + SECOND_NS, "sib5"))
        assertThat(empty.findings).hasSize(1)
    }

    @Test
    fun `the state survives a checkpoint and a broken state never throws`() {
        val lane = watched(Lane(analyzer))
        lane.feed(serving(start, neighbours = 1), neighbour(start, OTHER_TAC), sib(start, "SIB5", count = 2))
        val bytes = lane.stateBytes()
        assertThat(LonesomeCellState.decode(bytes).encode()).isEqualTo(bytes)
        assertThat(LonesomeCellState.decode(bytes).sibs.single().empty).isFalse()

        val random = Random(3)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 160))
            analyzer.onEvent(serving(start), simContext(), junk, start)
            analyzer.onTick(simContext(), junk, start)
        }
        assertThat(LonesomeCellState.decode(byteArrayOf(1, 0))).isEqualTo(LonesomeCellState())

        // Many cells in a short time stay bounded.
        val crowded = watched(Lane(analyzer))
        for (i in 0 until 3 * LonesomeCellState.MAX_SIBS) crowded.feed(sib(start + i * SECOND_NS, "SIB4", count = 1, cellId = SERVING + i))
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).sibs.size).isEqualTo(LonesomeCellState.MAX_SIBS)
    }

    @Test
    fun `a state of the version before the area code check was removed is still read`() {
        val cellA = CellId(NetType.NET_TYPE_LTE.value, "001", "01", SERVING_TAC.toLong(), SERVING, 17, 1300)
        val cellB = cellA.copy(cellId = SERVING + 1)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun cell(c: CellId) {
                out.writeInt(c.netType)
                out.writeUTF(c.mcc)
                out.writeUTF(c.mnc)
                out.writeLong(c.tac)
                out.writeLong(c.cellId)
                out.writeInt(c.pci)
                out.writeInt(c.arfcn)
            }
            out.writeByte(6)
            out.writeLong(11L) // first event
            out.writeLong(12L) // last own change
            out.writeInt(1)
            out.writeLong(13L) // open transaction
            out.writeInt(1)
            out.writeLong(14L) // lasting lock
            out.writeInt(1)
            cell(cellA) // reported by the area code check
            out.writeInt(2)
            for ((index, c) in listOf(cellA, cellB).withIndex()) {
                out.writeByte(4)
                cell(c)
                out.writeLong(100L + index)
                out.writeLong(200L + index)
                out.writeBoolean(index == 0)
                out.writeInt(1)
                out.writeLong(4700L) // area code of the block
            }
            out.writeLong(15L) // reset
            out.writeInt(2)
            cell(cellB)
            cell(cellA)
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
        // The analyzer reads decoded system information, not the framework cell list.
        assertThat(asset.consumes).doesNotContain("CellObserved")
        assertThat(asset.consumes).contains("SystemInfoObserved")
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
        const val SERVING = 0x3001L
        const val SERVING_TAC = 4660
        const val OTHER_TAC = 4700
    }
}
