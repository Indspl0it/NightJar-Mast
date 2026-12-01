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

    private fun sib(atNs: Long, name: String, count: Int = 0, complete: Boolean? = true) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        system_info_observed = SystemInfoObserved(sib = name, cell = key(SERVING), neighbour_count = count, chain_complete = complete),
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
    fun `the deadline is the end of the open poll window`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), BASE_NS)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), BASE_NS)).isNull()

        val lane = watched(Lane(analyzer))
        lane.feed(serving(start))
        val state = lane.stateBytes()
        val open = LonesomeCellState.decode(state).poll
        assertThat(open).isNotNull()
        val deadline = analyzer.nextDeadlineNs(state, start)
        assertThat(deadline).isEqualTo(open!!.startNs + LonesomeCellAnalyzer.POLL_WINDOW_NS + 1L)

        // One nanosecond before the deadline the poll stays open; at the deadline the tick closes it.
        assertThat(LonesomeCellState.decode(analyzer.onTick(simContext(), state, deadline!! - 1L).state).poll).isNotNull()
        assertThat(LonesomeCellState.decode(analyzer.onTick(simContext(), state, deadline).state).poll).isNull()
    }

    /** Starts the watch at [BASE_NS] with a quiet event. */
    private fun watched(lane: Lane): Lane = lane.also { it.feed(registration(BASE_NS, RegistrationState.State.STATE_REGISTERED_HOME)) }

    @Test
    fun `three empty polls on one cell are a weak finding`() {
        val lane = watched(Lane(analyzer))
        val polls = (0 until 3).map { serving(start + it * 10 * SECOND_NS) }
        lane.feed(*polls.toTypedArray())
        // The third poll is complete when a later event or a tick comes.
        val finding = lane.tick(start + 30 * SECOND_NS).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_EMPTY)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactlyElementsIn(polls.map { it.seq }).inOrder()
        // Reported once per cell.
        lane.feed(serving(start + 40 * SECOND_NS), serving(start + 50 * SECOND_NS))
        lane.tick(start + 60 * SECOND_NS)
        assertThat(lane.findings).hasSize(1)
    }

    @Test
    fun `neighbours with the serving area code give nothing`() {
        val lane = watched(Lane(analyzer))
        for (i in 0 until 5) {
            val at = start + i * 10 * SECOND_NS
            lane.feed(serving(at, neighbours = 2), neighbour(at, SERVING_TAC), neighbour(at, OTHER_TAC))
        }
        lane.tick(start + 60 * SECOND_NS)
        assertThat(lane.findings).isEmpty()
    }

    @Test
    fun `every same-type neighbour in another area is a finding, other types and sentinels are ignored`() {
        val lane = watched(Lane(analyzer))
        val s = serving(start, neighbours = 2)
        val n1 = neighbour(start, OTHER_TAC)
        val n2 = neighbour(start, OTHER_TAC + 1)
        lane.feed(s, n1, n2)
        val finding = lane.tick(start + 5 * SECOND_NS).single()
        assertThat(finding.reason).isEqualTo(LonesomeCellAnalyzer.REASON_AREA)
        assertThat(finding.evidenceSeqs).containsExactly(s.seq, n1.seq, n2.seq).inOrder()

        val other = watched(Lane(analyzer))
        other.feed(
            serving(start, neighbours = 3),
            neighbour(start, Int.MAX_VALUE),
            neighbour(start, 0xFFFE),
            neighbour(start, OTHER_TAC, NetType.NET_TYPE_GSM),
        )
        other.tick(start + 5 * SECOND_NS)
        assertThat(other.findings).isEmpty()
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
        locked.feed(serving(start, netType = gsm), serving(start + 10 * SECOND_NS, netType = gsm), serving(start + 20 * SECOND_NS, netType = gsm))
        locked.tick(start + 30 * SECOND_NS)
        assertThat(locked.findings).isEmpty()

        // After the revert and the window, the run reports again.
        val reverted = watched(Lane(analyzer))
        reverted.feed(enforcement(BASE_NS + SECOND_NS, EnforcementEvent.Phase.PHASE_COMMITTED), enforcement(BASE_NS + 2 * SECOND_NS, EnforcementEvent.Phase.PHASE_REVERTED))
        reverted.feed(serving(start), serving(start + 10 * SECOND_NS), serving(start + 20 * SECOND_NS))
        assertThat(reverted.tick(start + 30 * SECOND_NS)).hasSize(1)

        // An enforcement event within two minutes.
        val recent = watched(Lane(analyzer))
        recent.feed(enforcement(start - 30 * SECOND_NS, EnforcementEvent.Phase.PHASE_ABORTED))
        recent.feed(serving(start), serving(start + 10 * SECOND_NS), serving(start + 20 * SECOND_NS))
        recent.tick(start + 30 * SECOND_NS)
        assertThat(recent.findings).isEmpty()

        // Watched for less than two minutes.
        val young = Lane(analyzer)
        young.feed(serving(BASE_NS), serving(BASE_NS + 10 * SECOND_NS), serving(BASE_NS + 20 * SECOND_NS))
        young.tick(BASE_NS + 30 * SECOND_NS)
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
            lane.feed(serving(start), serving(start + 10 * SECOND_NS), serving(start + 20 * SECOND_NS))
            assertWithMessage(action).that(lane.tick(start + 30 * SECOND_NS).map { it.reason })
                .containsExactly(LonesomeCellAnalyzer.REASON_EMPTY)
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
    fun `cell polls between SIB records do not repeat the SIB finding`() {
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
        watched(ctx).feed(serving(start), serving(start + 10 * SECOND_NS), serving(start + 20 * SECOND_NS))
        ctx.tick(start + 30 * SECOND_NS)
        assertThat(ctx.findings).isEmpty()
    }

    @Test
    fun `a loss of service, another cell or a low-confidence poll breaks the run`() {
        val lost = watched(Lane(analyzer))
        lost.feed(serving(start), serving(start + 10 * SECOND_NS))
        lost.feed(registration(start + 15 * SECOND_NS, RegistrationState.State.STATE_SEARCHING))
        lost.feed(serving(start + 20 * SECOND_NS))
        lost.tick(start + 30 * SECOND_NS)
        assertThat(lost.findings).isEmpty()

        val moved = watched(Lane(analyzer))
        moved.feed(serving(start), serving(start + 10 * SECOND_NS, cellId = SERVING + 1), serving(start + 20 * SECOND_NS))
        moved.tick(start + 30 * SECOND_NS)
        assertThat(moved.findings).isEmpty()

        val low = watched(Lane(analyzer))
        low.feed(serving(start), serving(start + 10 * SECOND_NS), serving(start + 20 * SECOND_NS, confidence = Confidence.CONFIDENCE_LOW))
        low.tick(start + 30 * SECOND_NS)
        assertThat(low.findings).isEmpty()

        // Polls of the other SIM never count for this SIM.
        val other = watched(Lane(analyzer))
        other.feed(serving(start, sim = 1), serving(start + 10 * SECOND_NS, sim = 1), serving(start + 20 * SECOND_NS, sim = 1))
        other.tick(start + 30 * SECOND_NS)
        assertThat(other.findings).isEmpty()
    }

    @Test
    fun `the state survives a checkpoint and a broken state never throws`() {
        val lane = watched(Lane(analyzer))
        lane.feed(serving(start, neighbours = 1), neighbour(start, OTHER_TAC), sib(start, "SIB4"))
        val bytes = lane.stateBytes()
        assertThat(LonesomeCellState.decode(bytes).encode()).isEqualTo(bytes)
        assertThat(LonesomeCellState.decode(bytes).poll).isNotNull()

        val random = Random(3)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 160))
            analyzer.onEvent(serving(start), simContext(), junk, start)
            analyzer.onTick(simContext(), junk, start)
        }
        assertThat(LonesomeCellState.decode(byteArrayOf(1, 0))).isEqualTo(LonesomeCellState())

        // Many neighbours in one poll stay bounded.
        val crowded = watched(Lane(analyzer))
        crowded.feed(serving(start, neighbours = 100))
        repeat(100) { crowded.feed(neighbour(start, SERVING_TAC)) }
        assertThat(LonesomeCellState.decode(crowded.stateBytes()).poll?.neighbourSeqs?.size).isEqualTo(LonesomeCellState.MAX_NEIGHBOURS)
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
    }

    @Test
    fun `a missing required capability blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("lonesome-cell")
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.cell.neighbours") to Availability(AvailabilityStatus.UNAVAILABLE, "no_source", null, AvailabilityConfidence.PROBED),
                CapabilityId("ctx.enforcement.own_net_type_change") to Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED),
            ),
            reachableConfidence = mapOf("CellObserved" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(CapabilityId("obs.cell.neighbours") to setOf("CellObserved")),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs).map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("lonesome_cell_unavailable_")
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
