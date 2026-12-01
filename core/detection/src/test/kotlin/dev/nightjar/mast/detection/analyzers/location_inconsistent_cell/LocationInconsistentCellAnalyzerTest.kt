package dev.nightjar.mast.detection.analyzers.location_inconsistent_cell

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.detection.analyzers.network_downgrade.BASE_NS
import dev.nightjar.mast.detection.analyzers.network_downgrade.BASE_WALL_MS
import dev.nightjar.mast.detection.analyzers.network_downgrade.CORPUS
import dev.nightjar.mast.detection.analyzers.network_downgrade.Lane
import dev.nightjar.mast.detection.analyzers.network_downgrade.SECOND_NS
import dev.nightjar.mast.detection.analyzers.network_downgrade.corpus
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtureDir
import dev.nightjar.mast.detection.analyzers.network_downgrade.fixtures
import dev.nightjar.mast.detection.analyzers.network_downgrade.laneFor
import dev.nightjar.mast.detection.analyzers.network_downgrade.simContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.random.Random

class LocationInconsistentCellAnalyzerTest {
    private val analyzer = LocationInconsistentCellAnalyzer()
    private var seq = 0L

    private fun base(atNs: Long, sim: Int, confidence: Confidence = Confidence.CONFIDENCE_HIGH) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    private fun cell(atNs: Long, cellId: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        base(atNs, sim, confidence).copy(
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

    private fun fix(atNs: Long, latE7: Int, lonE7: Int = LON, accuracy: Int = 50, valid: Boolean = true) = base(atNs, -1).copy(
        position_observed = PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_FUSED,
            lat_e7 = latE7,
            lon_e7 = lonE7,
            accuracy_m = accuracy,
            valid = valid,
        ),
    )

    private fun power(atNs: Long, airplane: Boolean) = base(atNs, -1).copy(
        radio_power_changed = RadioPowerChanged(airplane_mode = airplane, radio_on = !airplane, cause = RadioPowerChanged.Cause.CAUSE_USER),
    )

    /** Learns tower [cellId] at latitude [latE7] at time [atNs]. */
    private fun learn(lane: Lane, atNs: Long, cellId: Long, latE7: Int) {
        lane.feed(fix(atNs, latE7), cell(atNs + SECOND_NS, cellId))
    }

    @Test
    fun `a serving tower 45 km from its place in the history is a weak finding`() {
        val lane = Lane(analyzer)
        learn(lane, BASE_NS, TOWER_X, LAT_A)
        val later = BASE_NS + DAY
        val position = fix(later, LAT_A + KM_45)
        val serving = cell(later + SECOND_NS, TOWER_X)
        assertThat(lane.feed(position)).isEmpty()
        val finding = lane.feed(serving).single()
        assertThat(finding.reason).isEqualTo(LocationInconsistentCellAnalyzer.REASON_FAR)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.LOW)
        assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(finding.incidentType).isEqualTo(IncidentType.UNTRUSTED_TOWER)
        assertThat(finding.evidenceSeqs).containsExactly(serving.seq, position.seq).inOrder()
    }

    @Test
    fun `a tower with no history gives nothing and is recorded as having no record`() {
        val lane = Lane(analyzer)
        lane.feed(fix(BASE_NS, LAT_A), cell(BASE_NS + SECOND_NS, TOWER_X))
        assertThat(lane.findings).isEmpty()
        val state = LocationInconsistentCellState.decode(lane.stateBytes())
        assertThat(state.noPrior?.cellId).isEqualTo(TOWER_X)
        assertThat(state.places.single().fixes).isEqualTo(1)
    }

    @Test
    fun `a far position is reported once per interval and never learned`() {
        val lane = Lane(analyzer)
        learn(lane, BASE_NS, TOWER_X, LAT_A)
        val later = BASE_NS + DAY
        repeat(5) { lane.feed(fix(later + it * 30 * SECOND_NS, LAT_A + KM_45), cell(later + it * 30 * SECOND_NS + SECOND_NS, TOWER_X)) }
        assertThat(lane.findings).hasSize(1)
        val place = LocationInconsistentCellState.decode(lane.stateBytes()).places.single()
        assertThat(place.latE7).isEqualTo(LAT_A)

        val nextDay = later + DAY
        lane.feed(fix(nextDay, LAT_A + KM_45), cell(nextDay + SECOND_NS, TOWER_X))
        assertThat(lane.findings).hasSize(2)
    }

    @Test
    fun `a nearby position moves the mean place`() {
        val lane = Lane(analyzer)
        learn(lane, BASE_NS, TOWER_X, LAT_A)
        learn(lane, BASE_NS + DAY, TOWER_X, LAT_A + 20_000)
        val place = LocationInconsistentCellState.decode(lane.stateBytes()).places.single()
        assertThat(place.latE7).isEqualTo(LAT_A + 10_000)
        assertThat(place.fixes).isEqualTo(2)
        assertThat(lane.findings).isEmpty()
    }

    /** Learns towers A, B and C, with B 500 km from the other two, and returns the end time. */
    private fun learnThree(lane: Lane): Long {
        learn(lane, BASE_NS, TOWER_A, LAT_A)
        learn(lane, BASE_NS + HOUR, TOWER_B, LAT_A + KM_500)
        learn(lane, BASE_NS + 2 * HOUR, TOWER_C, LAT_A)
        return BASE_NS + 3 * HOUR
    }

    @Test
    fun `three serving towers that imply more than 350 km per hour without flight context are a finding`() {
        val lane = Lane(analyzer)
        val start = learnThree(lane)
        val a = cell(start, TOWER_A)
        val b = cell(start + 300 * SECOND_NS, TOWER_B)
        val c = cell(start + 600 * SECOND_NS, TOWER_C)
        assertThat(lane.feed(a, b)).isEmpty()
        val finding = lane.feed(c).single()
        assertThat(finding.reason).isEqualTo(LocationInconsistentCellAnalyzer.REASON_SPEED)
        assertThat(finding.evidenceSeqs).containsExactly(a.seq, b.seq, c.seq).inOrder()
        // The same chain does not report again.
        assertThat(lane.feed(cell(start + 601 * SECOND_NS, TOWER_C))).isEmpty()
    }

    @Test
    fun `airplane mode in the last 30 minutes explains the speed`() {
        val lane = Lane(analyzer)
        val start = learnThree(lane)
        lane.feed(power(start - 20 * 60 * SECOND_NS, airplane = true), power(start - 15 * 60 * SECOND_NS, airplane = false))
        lane.feed(cell(start, TOWER_A), cell(start + 300 * SECOND_NS, TOWER_B), cell(start + 600 * SECOND_NS, TOWER_C))
        assertThat(lane.findings).isEmpty()

        // Airplane mode still on.
        val on = Lane(analyzer)
        val start2 = learnThree(on)
        on.feed(power(start2 - 60 * 60 * SECOND_NS, airplane = true))
        on.feed(cell(start2, TOWER_A), cell(start2 + 300 * SECOND_NS, TOWER_B), cell(start2 + 600 * SECOND_NS, TOWER_C))
        assertThat(on.findings).isEmpty()
    }

    @Test
    fun `an unknown flight context or a tower with no place gives no speed finding`() {
        // A restored history with no watch time: the flight context is not known yet.
        val lane = Lane(analyzer)
        val learned = Lane(analyzer)
        val start = learnThree(learned)
        val history = LocationInconsistentCellState.decode(learned.stateBytes())
        val fresh = LocationInconsistentCellState(places = history.places)
        val step1 = analyzer.onEvent(cell(start, TOWER_A), simContext(), fresh.encode(), start)
        val step2 = analyzer.onEvent(cell(start + 300 * SECOND_NS, TOWER_B), simContext(), step1.state, start)
        val step3 = analyzer.onEvent(cell(start + 600 * SECOND_NS, TOWER_C), simContext(), step2.state, start)
        assertThat(step1.findings + step2.findings + step3.findings).isEmpty()

        // An unknown tower in the middle breaks the chain.
        lane.feed(*learnedEvents())
        lane.feed(cell(start, TOWER_A), cell(start + 150 * SECOND_NS, TOWER_UNKNOWN), cell(start + 300 * SECOND_NS, TOWER_B))
        assertThat(lane.findings).isEmpty()
    }

    private fun learnedEvents(): Array<NormalizedEvent> = arrayOf(
        fix(BASE_NS, LAT_A), cell(BASE_NS + SECOND_NS, TOWER_A),
        fix(BASE_NS + HOUR, LAT_A + KM_500), cell(BASE_NS + HOUR + SECOND_NS, TOWER_B),
        fix(BASE_NS + 2 * HOUR, LAT_A), cell(BASE_NS + 2 * HOUR + SECOND_NS, TOWER_C),
    )

    @Test
    fun `unknown positions and records are ignored`() {
        val lane = Lane(analyzer)
        learn(lane, BASE_NS, TOWER_X, LAT_A)
        val later = BASE_NS + DAY
        // Not valid, too coarse, out of range.
        lane.feed(fix(later, LAT_A + KM_45, valid = false), cell(later + SECOND_NS, TOWER_X))
        lane.feed(fix(later + 2 * SECOND_NS, LAT_A + KM_45, accuracy = 10_000), cell(later + 3 * SECOND_NS, TOWER_X))
        lane.feed(fix(later + 4 * SECOND_NS, 1_000_000_000), cell(later + 5 * SECOND_NS, TOWER_X))
        assertThat(lane.findings).isEmpty()

        // A low-confidence or device-wide serving record does not count.
        val other = Lane(analyzer)
        learn(other, BASE_NS, TOWER_X, LAT_A)
        other.feed(fix(later, LAT_A + KM_45))
        other.feed(cell(later + SECOND_NS, TOWER_X, confidence = Confidence.CONFIDENCE_LOW))
        other.feed(cell(later + 2 * SECOND_NS, TOWER_X, sim = -1))
        assertThat(other.findings).isEmpty()

        // A stale position.
        val stale = Lane(analyzer)
        learn(stale, BASE_NS, TOWER_X, LAT_A)
        stale.feed(fix(later, LAT_A + KM_45), cell(later + 10 * 60 * SECOND_NS, TOWER_X))
        assertThat(stale.findings).isEmpty()

        assertThat(LocationInconsistentCellAnalyzer.towerOf(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", cell_id = Long.MAX_VALUE)))
            .isNull()
        assertThat(LocationInconsistentCellAnalyzer.towerOf(CellKey(net_type = NetType.NET_TYPE_NR_NSA, mcc = "001", mnc = "01", cell_id = 0L)))
            .isNull()
    }

    @Test
    fun `the history is bounded and the state survives a checkpoint`() {
        val lane = Lane(analyzer)
        for (i in 1..(LocationInconsistentCellState.MAX_TOWERS + 20)) {
            lane.feed(fix(BASE_NS + i * 10 * SECOND_NS, LAT_A), cell(BASE_NS + i * 10 * SECOND_NS + SECOND_NS, i.toLong()))
        }
        val state = LocationInconsistentCellState.decode(lane.stateBytes())
        assertThat(state.places).hasSize(LocationInconsistentCellState.MAX_TOWERS)
        assertThat(state.places.none { it.tower.cellId == 1L }).isTrue()
        assertThat(state.encode()).isEqualTo(lane.stateBytes())
        assertThat(lane.stateBytes().size).isLessThan(64 * 1024)

        val random = Random(5)
        repeat(200) {
            val junk = random.nextBytes(random.nextInt(0, 120))
            analyzer.onEvent(cell(BASE_NS, TOWER_X), simContext(), junk, BASE_NS)
            analyzer.onTick(simContext(), junk, BASE_NS)
        }
        assertThat(LocationInconsistentCellState.decode(byteArrayOf(1))).isEqualTo(LocationInconsistentCellState())
    }

    @Test
    fun `the distance is the great-circle distance`() {
        val d = LocationInconsistentCellAnalyzer.distanceM(LAT_A, LON, LAT_A + KM_45, LON)
        assertThat(d).isWithin(500.0).of(45_000.0)
        assertThat(LocationInconsistentCellAnalyzer.distanceM(0, 1_799_999_999, 0, -1_799_999_999)).isLessThan(100.0)
    }

    @Test
    fun `every fixture gives the expected findings`() {
        val all = fixtures(fixtureDir(LocationInconsistentCellAnalyzer.ID))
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

    @Test
    fun `an old position sets no deadline because a tick only drops it`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
        val at = 1_000L * SECOND_NS
        val state = LocationInconsistentCellState(fix = Fix(latE7 = 10, lonE7 = 20, accuracyM = 5L, atNs = at, seq = 1L)).encode()
        assertThat(analyzer.nextDeadlineNs(state, at)).isNull()
    }

    private companion object {
        const val HOUR = 3_600L * SECOND_NS
        const val DAY = 24L * HOUR

        // Synthetic places at sea, not real fixes.
        const val LAT_A = 100_000_000
        const val LON = 700_000_000
        const val KM_45 = 4_050_000
        const val KM_500 = 45_000_000

        const val TOWER_X = 0x1001L
        const val TOWER_A = 0x2001L
        const val TOWER_B = 0x2002L
        const val TOWER_C = 0x2003L
        const val TOWER_UNKNOWN = 0x2999L
    }
}
