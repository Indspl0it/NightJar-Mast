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
     * One neighbour block at [atNs] whose every listed area code differs from the area code of the
     * serving cell: SIB4 on LTE, SI2 on 2G, and SIB4 on any other type (a 5G cell never gives a
     * finding).
     */
    private fun differing(
        atNs: Long,
        cellId: Long = SERVING,
        netType: NetType = NetType.NET_TYPE_LTE,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ): Array<NormalizedEvent> = arrayOf(
        sib(
            atNs,
            if (netType == NetType.NET_TYPE_GSM) "SI2" else "SIB4",
            netType = netType,
            cellId = cellId,
            tacs = listOf(OTHER_TAC),
            confidence = confidence,
        ),
    )

    private fun enforcement(atNs: Long, phase: EnforcementEvent.Phase, txn: Long = 3L, action: String = "block_3g") = base(atNs, sim = -1).copy(
        enforcement_event = EnforcementEvent(feature_id = action, action_id = action, txn_id = txn, phase = phase),
    )

    private fun registration(atNs: Long, state: RegistrationState.State) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        registration_state = RegistrationState(state = state, net_type = NetType.NET_TYPE_LTE, plmn_mcc = "001", plmn_mnc = "01", sim_present = true),
    )

    /** The time after the own-change window, so the own-change state is known. */
    private val start = BASE_NS + 200 * SECOND_NS

    @Test
    fun `the analyzer has no timer and a tick changes nothing`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), BASE_NS)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), BASE_NS)).isNull()

        val lane = watched(Lane(analyzer))
        lane.feed(*differing(start), serving(start + SECOND_NS))
        val state = lane.stateBytes()
        assertThat(analyzer.nextDeadlineNs(state, start)).isNull()
        assertThat(analyzer.onTick(simContext(), state, start + 100 * SECOND_NS).state).isEqualTo(state)
        assertThat(analyzer.onTick(simContext(), state, start + 100 * SECOND_NS).findings).isEmpty()
    }

    /** Starts the watch at [BASE_NS] with a quiet event. */
    private fun watched(lane: Lane): Lane = lane.also { it.feed(registration(BASE_NS, RegistrationState.State.STATE_REGISTERED_HOME)) }

    @Test
    fun `framework cell polls never give a finding on any network type`() {
        for (type in listOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM, NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA)) {
            val lane = watched(Lane(analyzer))
            // A serving record without neighbours is what a phone that reports no neighbours gives.
            for (i in 0 until 6) lane.feed(serving(start + i * 10 * SECOND_NS, netType = type))
            // A poll whose neighbours all sit in another area is not read either: only decoded blocks count.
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
    fun `a neighbour set in another area is a weak finding, reported once per cell`() {
        val lane = watched(Lane(analyzer))
        val events = differing(start)
        val finding = lane.feed(*events).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_AREA)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactlyElementsIn(events.map { it.seq }).inOrder()
        // The same cell does not report again.
        lane.feed(*differing(start + 40 * SECOND_NS))
        lane.feed(*differing(start + 50 * SECOND_NS))
        assertThat(lane.findings).hasSize(1)
    }

    @Test
    fun `no 5G serving cell gives an area code finding`() {
        for (type in listOf(NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NR_NSA)) {
            val lane = watched(Lane(analyzer))
            lane.feed(*differing(start, netType = type))
            assertWithMessage(type.name).that(lane.findings).isEmpty()
        }
    }

    @Test
    fun `a 2G serving cell with neighbours in another area is a finding`() {
        val lane = watched(Lane(analyzer))
        assertThat(lane.feed(*differing(start, netType = NetType.NET_TYPE_GSM)).map { it.reason })
            .containsExactly(LonesomeCellAnalyzer.REASON_AREA)
    }

    @Test
    fun `the reported cells are a bounded set, so two cells in turn report once each`() {
        val lane = watched(Lane(analyzer))
        // Cell A, cell B, cell A again, cell B again: two findings, not four.
        lane.feed(*differing(start, cellId = SERVING))
        lane.feed(*differing(start + 10 * SECOND_NS, cellId = SERVING + 1))
        lane.feed(*differing(start + 20 * SECOND_NS, cellId = SERVING))
        lane.feed(*differing(start + 30 * SECOND_NS, cellId = SERVING + 1))
        assertThat(lane.findings.map { it.cellKey?.cell_id }).containsExactly(SERVING, SERVING + 1).inOrder()

        // Past the bound the oldest cell is forgotten and the set never grows over the bound.
        val many = watched(Lane(analyzer))
        val cells = LonesomeCellState.MAX_REPORTED + 3
        for (i in 0 until cells) many.feed(*differing(start + i * 10L * SECOND_NS, cellId = SERVING + i))
        assertThat(many.findings).hasSize(cells)
        assertThat(LonesomeCellState.decode(many.stateBytes()).areaReported).hasSize(LonesomeCellState.MAX_REPORTED)
        many.feed(*differing(start + (cells + 1) * 10L * SECOND_NS, cellId = SERVING))
        assertThat(many.findings).hasSize(cells + 1)
    }

    @Test
    fun `a block that lists the area code of the serving cell gives nothing`() {
        val lane = watched(Lane(analyzer))
        for (i in 0 until 5) {
            lane.feed(sib(start + i * 10 * SECOND_NS, "SIB4", tacs = listOf(SERVING_TAC, OTHER_TAC)))
        }
        lane.tick(start + 60 * SECOND_NS)
        assertThat(lane.findings).isEmpty()

        // The area codes of the blocks of one cell are joined: the SIB5 that lists the own code first
        // keeps a later SIB4 with other codes quiet.
        val joined = watched(Lane(analyzer))
        joined.feed(sib(start, "SIB5", tacs = listOf(SERVING_TAC)), sib(start + SECOND_NS, "SIB4", tacs = listOf(OTHER_TAC)))
        assertThat(joined.findings).isEmpty()
    }

    @Test
    fun `every listed neighbour area code in another area is a finding, sentinels and reserved codes are ignored`() {
        val lane = watched(Lane(analyzer))
        val block = sib(start, "SIB4", tacs = listOf(OTHER_TAC, OTHER_TAC + 1))
        val finding = lane.feed(block).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_AREA)
        assertThat(finding.evidenceSeqs).containsExactly(block.seq)

        // Reserved area codes and a framework sentinel are left out, so nothing is left to compare.
        val other = watched(Lane(analyzer))
        other.feed(sib(start, "SIB4", tacs = listOf(Int.MAX_VALUE, 0xFFFE, 0), count = 3))
        assertThat(other.findings).isEmpty()

        // An unknown area code of the serving cell gives nothing.
        val sentinel = watched(Lane(analyzer))
        sentinel.feed(sib(start, "SIB4", tacs = listOf(OTHER_TAC), cellTac = Int.MAX_VALUE))
        assertThat(sentinel.findings).isEmpty()

        // The blocks of a cell join over SIB4 and SIB5: the cell reports once.
        val both = watched(Lane(analyzer))
        val four = sib(start, "SIB4", tacs = listOf(OTHER_TAC), cellId = SERVING + 7)
        val five = sib(start + 5 * SECOND_NS, "SIB5", tacs = listOf(OTHER_TAC + 2), cellId = SERVING + 7)
        both.feed(four)
        assertThat(both.findings.map { it.evidenceSeqs }).containsExactly(listOf(four.seq))
        assertThat(both.feed(five)).isEmpty()
    }

    @Test
    fun `a block older than the window never pairs with a new one`() {
        val lane = watched(Lane(analyzer))
        // The SIB5 with the own area code is older than ten minutes when the SIB4 arrives.
        lane.feed(sib(start, "SIB5", tacs = listOf(SERVING_TAC)))
        val found = lane.feed(sib(start + 11 * 60 * SECOND_NS, "SIB4", tacs = listOf(OTHER_TAC)))
        assertThat(found.map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_AREA)
    }

    @Test
    fun `an empty SIB4 and an empty SIB5 of the serving cell are a finding`() {
        val lane = watched(Lane(analyzer))
        val four = sib(start, "SIB4")
        val five = sib(start + 5 * SECOND_NS, "SIB5")
        assertThat(lane.feed(four)).isEmpty()
        val finding = lane.feed(five).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_SIB)
        assertThat(finding.evidenceSeqs).containsExactly(four.seq, five.seq).inOrder()

        // A block with carriers, or an incomplete chain, gives nothing.
        val full = watched(Lane(analyzer))
        full.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", count = 2))
        val partial = watched(Lane(analyzer))
        partial.feed(sib(start, "SIB4"), sib(start + SECOND_NS, "SIB5", complete = false))
        assertThat(full.findings + partial.findings).isEmpty()
    }

    @Test
    fun `an own change, an active lock or an unknown own-change state gives nothing`() {
        // A committed network-type lock that is not reverted, on a 2G serving cell.
        val gsm = NetType.NET_TYPE_GSM
        val locked = watched(Lane(analyzer))
        locked.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_BEGIN), enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED))
        locked.feed(*differing(start, netType = gsm))
        assertThat(locked.findings).isEmpty()

        // After the revert and the window, the check reports again.
        val reverted = watched(Lane(analyzer))
        reverted.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED), enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_REVERTED))
        assertThat(reverted.feed(*differing(start, netType = gsm))).hasSize(1)

        // An enforcement event within two minutes.
        val recent = watched(Lane(analyzer))
        recent.feed(enforcement(start - 30 * SECOND_NS, EnforcementEvent.Phase.PHASE_ABORTED))
        recent.feed(*differing(start))
        assertThat(recent.findings).isEmpty()

        // Watched for less than two minutes.
        val young = Lane(analyzer)
        young.feed(*differing(BASE_NS + 10 * SECOND_NS))
        assertThat(young.findings).isEmpty()
    }

    @Test
    fun `Block 2G or another lasting change does not silence the detector on an LTE cell`() {
        for (action in listOf("block_2g", "block_3g", "telemetry_firewall")) {
            val lane = watched(Lane(analyzer))
            lane.feed(
                enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_BEGIN, action = action),
                enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED, action = action),
            )
            assertWithMessage(action).that(lane.feed(*differing(start)).map { it.reason })
                .containsExactly(LonesomeCellAnalyzer.REASON_AREA)
        }

        // A lasting change that is not a network-type lock is not kept as active.
        val firewall = watched(Lane(analyzer))
        firewall.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED, action = "telemetry_firewall"))
        assertThat(LonesomeCellState.decode(firewall.stateBytes()).activeChanges).isEmpty()
    }

    @Test
    fun `a network-type lock never silences the SIB check`() {
        val lane = watched(Lane(analyzer))
        lane.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED, action = "block_2g"))
        lane.feed(sib(start, "SIB4"))
        assertThat(lane.feed(sib(start + 5 * SECOND_NS, "SIB5")).map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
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
        watched(ctx).feed(*differing(start))
        assertThat(ctx.findings).isEmpty()
    }

    @Test
    fun `a loss of service silences the first minute, a low-confidence block and the other SIM give nothing`() {
        // The modem has measured no neighbours in the first minute after the link broke.
        val lost = watched(Lane(analyzer))
        lost.feed(registration(start, RegistrationState.State.STATE_SEARCHING))
        lost.feed(*differing(start + 30 * SECOND_NS))
        assertThat(lost.findings).isEmpty()
        // After the settle time the same block reports.
        assertThat(lost.feed(*differing(start + 100 * SECOND_NS, cellId = SERVING + 1))).hasSize(1)

        // A radio power change, a SIM change and a monitoring gap break the link in the same way.
        val gap = watched(Lane(analyzer))
        gap.feed(base(start, sim = -1).copy(monitoring_gap = MonitoringGap()))
        gap.feed(*differing(start + 30 * SECOND_NS))
        assertThat(gap.findings).isEmpty()

        val low = watched(Lane(analyzer))
        low.feed(*differing(start, confidence = Confidence.CONFIDENCE_LOW))
        assertThat(low.findings).isEmpty()
        // A block of low confidence that reaches the analyzer is dropped by the analyzer itself.
        val quietLow = analyzer.onEvent(
            differing(start, confidence = Confidence.CONFIDENCE_LOW).single(),
            simContext(),
            LonesomeCellState(firstEventNs = BASE_NS).encode(),
            start,
        )
        assertThat(quietLow.findings).isEmpty()

        // Blocks of the other SIM never count for this SIM.
        val other = watched(Lane(analyzer))
        other.feed(sib(start, "SIB4", tacs = listOf(OTHER_TAC), sim = 1))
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

        // The LTE block names do not apply to a 2G cell.
        val wrong = watched(Lane(analyzer))
        wrong.feed(sib(start, "SIB4", netType = gsm), sib(start + SECOND_NS, "SIB5", netType = gsm))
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
    fun `an LTE SIB check needs both blocks and never repeats for a reported cell`() {
        val lane = watched(Lane(analyzer))
        // SIB4 alone is not enough.
        assertThat(lane.feed(sib(start, "SIB4"))).isEmpty()
        // SIB5 after the window of ten minutes: the older SIB4 is gone.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS, "SIB5"))).isEmpty()
        // A new SIB4 within the window completes the pair.
        assertThat(lane.feed(sib(start + 11 * 60 * SECOND_NS + SECOND_NS, "SIB4")).map { it.reason }).containsExactly(LonesomeCellAnalyzer.REASON_SIB)
        // A second pair of the same cell is not reported again, and a second cell reports on its own.
        assertThat(lane.feed(sib(start + 12 * 60 * SECOND_NS, "SIB4"), sib(start + 12 * 60 * SECOND_NS + SECOND_NS, "SIB5"))).isEmpty()
        val other = lane.feed(
            sib(start + 13 * 60 * SECOND_NS, "SIB4", cellId = SERVING + 1),
            sib(start + 13 * 60 * SECOND_NS + SECOND_NS, "SIB5", cellId = SERVING + 1),
        )
        assertThat(other.map { it.cellKey?.cell_id }).containsExactly(SERVING + 1)
    }

    @Test
    fun `the state survives a checkpoint and a broken state never throws`() {
        val lane = watched(Lane(analyzer))
        lane.feed(serving(start, neighbours = 1), neighbour(start, OTHER_TAC), sib(start, "SIB5", tacs = listOf(SERVING_TAC)))
        val bytes = lane.stateBytes()
        assertThat(LonesomeCellState.decode(bytes).encode()).isEqualTo(bytes)
        assertThat(LonesomeCellState.decode(bytes).sibs.single().tacs).containsExactly(SERVING_TAC.toLong())

        val random = Random(3)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 160))
            analyzer.onEvent(serving(start), simContext(), junk, start)
            analyzer.onTick(simContext(), junk, start)
        }
        assertThat(LonesomeCellState.decode(byteArrayOf(1, 0))).isEqualTo(LonesomeCellState())

        // Many listed area codes in one block stay bounded.
        val crowded = watched(Lane(analyzer))
        crowded.feed(sib(start, "SIB4", tacs = (1..100).toList() + SERVING_TAC))
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).sibs.single().tacs.size)
            .isEqualTo(LonesomeCellState.MAX_NEIGHBOURS)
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
        assertThat(all.size).isAtLeast(4)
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
