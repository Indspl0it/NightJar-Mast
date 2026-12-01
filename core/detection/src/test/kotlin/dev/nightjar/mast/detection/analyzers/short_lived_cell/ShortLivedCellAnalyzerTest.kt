package dev.nightjar.mast.detection.analyzers.short_lived_cell

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.UnavailableState
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.service.control.CallActivity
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
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlin.random.Random

class ShortLivedCellAnalyzerTest {
    private val analyzer = ShortLivedCellAnalyzer()
    private var seq = 0L

    private fun base(atNs: Long, sim: Int) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    private fun fix(atNs: Long, latE7: Int, accuracy: Int = 50) = base(atNs, -1).copy(
        position_observed = PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_FUSED,
            lat_e7 = latE7,
            lon_e7 = LON,
            accuracy_m = accuracy,
            valid = true,
        ),
    )

    private fun cell(atNs: Long, cellId: Long, sim: Int = 0) = base(atNs, sim).copy(
        cell_observed = CellObserved(
            cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 4660, cell_id = cellId, pci = 17, arfcn = 1300),
            serving = true,
            registered = true,
            rsrp = -90,
            rsrq = Int.MIN_VALUE,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    private fun gap(atNs: Long) = base(atNs, -1).copy(
        monitoring_gap = MonitoringGap(start_elapsed_ns = atNs - 60 * SECOND_NS, end_elapsed_ns = atNs, reason = MonitoringGap.Reason.REASON_APP_KILLED),
    )

    private fun call(atNs: Long, state: CallStateChanged.State, emergency: Boolean, id: Int = 1, sim: Int = 0) = base(atNs, sim).copy(
        call_state_changed = CallStateChanged(
            call_hash = IdHash(value_ = ByteArray(16) { id.toByte() }.toByteString()),
            direction = CallStateChanged.Direction.DIRECTION_MO,
            state = state,
            emergency = emergency,
        ),
    )

    /** One visit to P on [day] with positions only, as in airplane mode: no serving report at all. */
    private fun visitWithoutService(lane: Lane, day: Int) {
        val start = BASE_NS + day * DAY
        for (m in 0..60 step 5) lane.feed(fix(start + m * 60 * SECOND_NS, LAT_P))
        lane.feed(fix(start + 90 * 60 * SECOND_NS, LAT_Q))
    }

    /**
     * One visit to P on [day] in which tower Y serves once between [before] and [after], then
     * tower A serves for the rest of the hour.
     */
    private fun visitWithY(lane: Lane, day: Int, before: List<NormalizedEvent> = emptyList(), after: List<NormalizedEvent> = emptyList()) {
        val start = BASE_NS + day * DAY
        lane.feed(fix(start, LAT_P))
        lane.feedAll(before)
        lane.feed(cell(start + 2 * SECOND_NS, TOWER_Y))
        lane.feedAll(after)
        for (m in 5..60 step 5) {
            val at = start + m * 60 * SECOND_NS
            lane.feed(fix(at, LAT_P), cell(at + SECOND_NS, TOWER_A))
        }
        lane.feed(fix(start + 90 * 60 * SECOND_NS, LAT_Q))
    }

    private fun yHash(): Long = TowerId(NetType.NET_TYPE_LTE.value, "001", "01", 4660, TOWER_Y).hash()

    private fun placeP(lane: Lane): Place =
        ShortLivedCellState.decode(lane.stateBytes()).places.single { it.key == ShortLivedCellAnalyzer.geohash(LAT_P / 1e7, LON / 1e7, 6) }

    /**
     * One visit to place P on [day]: a position every 5 minutes for [minutes], each followed by the
     * serving tower [towerAt] gives for that minute, then a position at Q that ends the visit.
     * Returns the serving events.
     */
    private fun visit(lane: Lane, day: Int, minutes: Int = 60, towerAt: (Int) -> Long = { TOWER_A }): List<NormalizedEvent> {
        val start = BASE_NS + day * DAY
        val served = ArrayList<NormalizedEvent>()
        for (m in 0..minutes step 5) {
            val at = start + m * 60 * SECOND_NS
            val serving = cell(at + SECOND_NS, towerAt(m))
            lane.feed(fix(at, LAT_P), serving)
            served += serving
        }
        lane.feed(fix(start + (minutes + 30) * 60 * SECOND_NS, LAT_Q))
        return served
    }

    /** Five visits over eight days, so P is familiar. */
    private fun familiarise(lane: Lane) {
        for (day in listOf(0, 2, 4, 6, 8)) visit(lane, day)
    }

    @Test
    fun `a new tower that served 40 minutes and is missing on the next 3 visits is a weak finding`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val served = visit(lane, 9) { m -> if (m <= 40) TOWER_Y else TOWER_A }
        val ys = served.filter { it.cell_observed?.cell?.cell_id == TOWER_Y }
        visit(lane, 10)
        visit(lane, 11)
        assertThat(lane.findings).isEmpty()
        visit(lane, 12)

        val finding = lane.findings.single()
        assertThat(finding.reason).isEqualTo(ShortLivedCellAnalyzer.REASON)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactly(ys.first().seq, ys.last().seq).inOrder()
        // The time of the first sighting.
        assertThat(finding.tsElapsedNs).isEqualTo(ys.first().ts_elapsed_ns)
        // Reported once: later visits stay quiet.
        visit(lane, 13)
        assertThat(lane.findings).hasSize(1)
    }

    @Test
    fun `a new tower seen again on the next visit gives nothing and joins the known towers`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visit(lane, 9) { m -> if (m <= 40) TOWER_Y else TOWER_A }
        visit(lane, 10) { m -> if (m == 10) TOWER_Y else TOWER_A }
        visit(lane, 11)
        visit(lane, 12)
        visit(lane, 13)
        assertThat(lane.findings).isEmpty()
        val place = ShortLivedCellState.decode(lane.stateBytes()).places.single { it.known.isNotEmpty() }
        assertThat(place.known).contains(TowerId(NetType.NET_TYPE_LTE.value, "001", "01", 4660, TOWER_Y).hash())
        assertThat(place.candidates).isEmpty()
    }

    @Test
    fun `a monitoring gap during the visits that follow gives nothing`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visit(lane, 9) { m -> if (m <= 40) TOWER_Y else TOWER_A }
        visit(lane, 10)
        lane.feed(gap(BASE_NS + 11 * DAY - 60 * SECOND_NS))
        visit(lane, 11)
        visit(lane, 12)
        visit(lane, 13)
        assertThat(lane.findings).isEmpty()
    }

    @Test
    fun `three visits in airplane mode after a new tower are not visits and give nothing`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visitWithY(lane, 9)
        for (day in 10..12) visitWithoutService(lane, day)
        assertThat(lane.findings).isEmpty()
        // The tower is still waiting for three visits with service.
        assertThat(placeP(lane).candidates.map { it.tower.hash() }).contains(yHash())

        visit(lane, 13)
        visit(lane, 14)
        assertThat(lane.findings).isEmpty()
        visit(lane, 15)
        assertThat(lane.findings.single().reason).isEqualTo(ShortLivedCellAnalyzer.REASON)
    }

    @Test
    fun `a visit without service does not count toward a familiar place`() {
        val lane = Lane(analyzer)
        for (day in listOf(0, 2, 4)) visit(lane, day)
        for (day in listOf(6, 8)) visitWithoutService(lane, day)
        assertThat(placeP(lane).visits).isEqualTo(3)
        assertThat(ShortLivedCellAnalyzer.familiar(placeP(lane))).isFalse()
    }

    @Test
    fun `a tower that serves during an emergency call is not used`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val start = BASE_NS + 9 * DAY
        visitWithY(
            lane,
            9,
            before = listOf(call(start + SECOND_NS, CallStateChanged.State.STATE_ACTIVE, emergency = true)),
            after = listOf(call(start + 3 * SECOND_NS, CallStateChanged.State.STATE_DISCONNECTED, emergency = true)),
        )
        for (day in 10..13) visit(lane, day)
        assertThat(lane.findings).isEmpty()
        assertThat(placeP(lane).candidates.map { it.tower.hash() }).doesNotContain(yHash())
        assertThat(placeP(lane).known).doesNotContain(yHash())
    }

    @Test
    fun `a tower that serves during an ordinary call is used`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val start = BASE_NS + 9 * DAY
        visitWithY(
            lane,
            9,
            before = listOf(call(start + SECOND_NS, CallStateChanged.State.STATE_ACTIVE, emergency = false)),
            after = listOf(call(start + 3 * SECOND_NS, CallStateChanged.State.STATE_DISCONNECTED, emergency = false)),
        )
        for (day in 10..12) visit(lane, day)
        assertThat(lane.findings.single().reason).isEqualTo(ShortLivedCellAnalyzer.REASON)
    }

    @Test
    fun `an emergency call on the other SIM also stops the sighting`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val start = BASE_NS + 9 * DAY
        visitWithY(
            lane,
            9,
            before = listOf(call(start + SECOND_NS, CallStateChanged.State.STATE_ACTIVE, emergency = true, sim = 1)),
            after = listOf(call(start + 3 * SECOND_NS, CallStateChanged.State.STATE_DISCONNECTED, emergency = true, sim = 1)),
        )
        for (day in 10..13) visit(lane, day)
        assertThat(lane.findings).isEmpty()
        assertThat(placeP(lane).candidates.map { it.tower.hash() }).doesNotContain(yHash())
    }

    @Test
    fun `the analyzer reads the emergency call from the SIM context`() {
        val start = BASE_NS + 9 * DAY
        val lane = Lane(analyzer)
        familiarise(lane)
        lane.feed(fix(start, LAT_P))
        val open = lane.stateBytes()
        val y = cell(start + SECOND_NS, TOWER_Y)
        val inCall = analyzer.onEvent(y, simContext().copy(callActivity = CallActivity.EMERGENCY_CALL), open, y.ts_elapsed_ns).state
        assertThat(ShortLivedCellState.decode(inCall)).isEqualTo(ShortLivedCellState.decode(open))
        val idle = analyzer.onEvent(y, simContext(), open, y.ts_elapsed_ns).state
        assertThat(ShortLivedCellState.decode(idle).places.single { it.key == placeP(lane).key }.candidates.map { it.tower.hash() })
            .containsExactly(yHash())
    }

    @Test
    fun `a visit whose only reports have no cell identity or come late still had service`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visitWithY(lane, 9)
        for (day in 10..12) {
            val start = BASE_NS + day * DAY
            lane.feed(fix(start, LAT_P))
            // A serving report without a usable cell identity.
            lane.feed(cellWithoutIdentity(start + SECOND_NS))
            // A serving report of a known tower 30 minutes after the last position: too late to be
            // a sighting, still proof of service.
            lane.feed(cell(start + 30 * 60 * SECOND_NS, TOWER_A))
            lane.feed(fix(start + 50 * 60 * SECOND_NS, LAT_P), fix(start + 90 * 60 * SECOND_NS, LAT_Q))
        }
        assertThat(lane.findings.single().reason).isEqualTo(ShortLivedCellAnalyzer.REASON)
    }

    @Test
    fun `the served visit survives a checkpoint and older states keep their places`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visitWithoutService(lane, 9)
        val saved = ShortLivedCellState.decode(lane.stateBytes())
        assertThat(ShortLivedCellState.decode(saved.encode())).isEqualTo(saved)
        assertThat(placeP(lane).servedVisit).isEqualTo(placeP(lane).visits)

        // One place with a served visit behind its visit counter, in the current layout.
        val place = placeP(lane).copy(servedVisit = placeP(lane).visits - 1)
        val current = ShortLivedCellState(current = null, places = listOf(place)).encode()
        assertThat(current[0].toInt()).isEqualTo(4)

        // The layout with a call memory after the places: the call memory is read past.
        val withCalls = ByteArrayOutputStream().also { bytes ->
            bytes.write(byteArrayOf(3) + current.copyOfRange(1, current.size))
            DataOutputStream(bytes).use { out ->
                out.writeInt(2)
                out.writeLong(7L)
                out.writeLong(-3L)
                out.writeBoolean(true)
                out.writeLong(BASE_NS)
            }
        }.toByteArray()
        assertThat(ShortLivedCellState.decode(withCalls).places).containsExactly(place)
        // A call memory with too many calls is broken, so the state starts again.
        withCalls[current.size + 3] = 99
        assertThat(ShortLivedCellState.decode(withCalls)).isEqualTo(ShortLivedCellState())

        // The layout before the served visit: the last 4 bytes of the only place are not there.
        val withoutServed = byteArrayOf(2) + current.copyOfRange(1, current.size - 4)
        assertThat(ShortLivedCellState.decode(withoutServed).places).containsExactly(place.copy(servedVisit = place.visits))
    }

    private fun cellWithoutIdentity(atNs: Long) = base(atNs, 0).copy(
        cell_observed = CellObserved(serving = true, registered = true, rsrp = -90, rsrq = Int.MIN_VALUE, sinr = Int.MIN_VALUE, rssi = Int.MIN_VALUE),
    )

    @Test
    fun `a place that is not familiar learns every tower`() {
        val lane = Lane(analyzer)
        for (day in listOf(0, 2, 4)) visit(lane, day)
        visit(lane, 5) { m -> if (m <= 40) TOWER_Y else TOWER_A }
        for (day in 6..9) visit(lane, day)
        assertThat(lane.findings).isEmpty()

        // Five visits in two days are not familiar either.
        val quick = Lane(analyzer)
        for (i in 0 until 5) visitAt(quick, BASE_NS + i * 6 * HOUR)
        val place = ShortLivedCellState.decode(quick.stateBytes()).places.single { it.known.isNotEmpty() }
        assertThat(ShortLivedCellAnalyzer.familiar(place)).isFalse()
    }

    private fun visitAt(lane: Lane, start: Long) {
        lane.feed(fix(start, LAT_P), cell(start + SECOND_NS, TOWER_A), fix(start + 2 * HOUR, LAT_Q))
    }

    @Test
    fun `a new tower that serves for more than two hours is not short-lived`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        visit(lane, 9, minutes = 180) { TOWER_Y }
        for (day in 10..13) visit(lane, day)
        assertThat(lane.findings).isEmpty()
    }

    @Test
    fun `unknown positions, stale positions and other SIMs give nothing`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val start = BASE_NS + 9 * DAY
        // A coarse position never makes a place, so the serving report has no place.
        lane.feed(fix(start, LAT_P + 1_000, accuracy = 5_000))
        // A serving report long after the last position does not count for the place.
        lane.feed(fix(start, LAT_P), cell(start + 30 * 60 * SECOND_NS, TOWER_Y))
        // The other SIM.
        lane.feed(fix(start + 31 * 60 * SECOND_NS, LAT_P), cell(start + 31 * 60 * SECOND_NS + SECOND_NS, TOWER_Y, sim = 1))
        lane.feed(fix(start + HOUR, LAT_Q))
        for (day in 10..13) visit(lane, day)
        assertThat(lane.findings).isEmpty()
        assertThat(ShortLivedCellAnalyzer.towerOf(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", cell_id = Long.MAX_VALUE))).isNull()
    }

    @Test
    fun `the next deadline is the end of the visit gap and the tick ends the visit from then on`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()

        val lane = Lane(analyzer)
        val start = BASE_NS + 9 * DAY
        lane.feed(fix(start, LAT_P))
        val open = lane.stateBytes()
        val deadline = analyzer.nextDeadlineNs(open, 0L)
        assertThat(deadline).isEqualTo(start + ShortLivedCellAnalyzer.VISIT_GAP_NS + 1)
        val before = analyzer.onTick(lane.context, open, deadline!! - 1).state
        assertThat(ShortLivedCellState.decode(before).current).isNotNull()
        val after = analyzer.onTick(lane.context, open, deadline).state
        assertThat(ShortLivedCellState.decode(after).current).isNull()
        assertThat(analyzer.nextDeadlineNs(after, 0L)).isNull()
    }

    @Test
    fun `a tick ends a visit after an hour without a position`() {
        val lane = Lane(analyzer)
        familiarise(lane)
        val start = BASE_NS + 9 * DAY
        lane.feed(fix(start, LAT_P), cell(start + SECOND_NS, TOWER_Y))
        lane.tick(start + 2 * HOUR)
        assertThat(ShortLivedCellState.decode(lane.stateBytes()).current).isNull()
    }

    @Test
    fun `the geohash matches the standard`() {
        assertThat(ShortLivedCellAnalyzer.geohash(57.64911, 10.40744, 11)).isEqualTo("u4pruydqqvj")
        assertThat(ShortLivedCellAnalyzer.geohash(LAT_P / 1e7, LON / 1e7, 6)).isNotEqualTo(ShortLivedCellAnalyzer.geohash(LAT_Q / 1e7, LON / 1e7, 6))
    }

    @Test
    fun `the state is bounded and survives a checkpoint`() {
        val lane = Lane(analyzer)
        for (i in 0 until ShortLivedCellState.MAX_PLACES + 8) {
            val at = BASE_NS + i * HOUR
            lane.feed(fix(at, LAT_P + i * 200_000))
            for (t in 0 until 80) lane.feed(cell(at + (t + 1) * SECOND_NS, 0x5000L + t))
        }
        val state = ShortLivedCellState.decode(lane.stateBytes())
        assertThat(state.places).hasSize(ShortLivedCellState.MAX_PLACES)
        assertThat(state.places.all { it.known.size <= ShortLivedCellState.MAX_KNOWN }).isTrue()
        assertThat(state.encode()).isEqualTo(lane.stateBytes())
        assertThat(lane.stateBytes().size).isLessThan(64 * 1024)

        val random = Random(9)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 160))
            analyzer.onEvent(cell(BASE_NS, TOWER_A), simContext(), junk, BASE_NS)
            analyzer.onTick(simContext(), junk, BASE_NS)
        }
        assertThat(ShortLivedCellState.decode(byteArrayOf(1, 1))).isEqualTo(ShortLivedCellState())
    }

    @Test
    fun `the code descriptor matches the asset descriptor`() {
        val asset = assetDescriptor("short-lived-cell")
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
    }

    @Test
    fun `a missing required capability blocks the analyzer and the descriptor names the state`() {
        val asset = assetDescriptor("short-lived-cell")
        val ok = Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED)
        val inputs = ActivationInputs(
            capabilities = mapOf(
                CapabilityId("obs.cell.serving") to ok,
                CapabilityId("obs.loc.position") to Availability(AvailabilityStatus.UNAVAILABLE, "no_location", null, AvailabilityConfidence.PROBED),
                CapabilityId("data.cell_history") to ok,
            ),
            reachableConfidence = mapOf("CellObserved" to Confidence.CONFIDENCE_HIGH),
            providedEventTypes = mapOf(CapabilityId("obs.cell.serving") to setOf("CellObserved")),
        )
        assertThat(ActivationPlanner.blockersOf(asset, inputs).map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        val reason = asset.unavailable.single { it.state == UnavailableState.UNAVAILABLE }.reason
        assertThat(reason.key).startsWith("short_lived_cell_unavailable_")
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(ShortLivedCellAnalyzer.ID))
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
        const val HOUR = 3_600L * SECOND_NS
        const val DAY = 24L * HOUR

        // Synthetic places at sea, not real fixes. Q is about 11 km north of P.
        const val LAT_P = 100_000_000
        const val LAT_Q = 101_000_000
        const val LON = 700_000_000

        const val TOWER_A = 0x4001L
        const val TOWER_Y = 0x4002L
    }
}
