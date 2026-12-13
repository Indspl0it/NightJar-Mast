package dev.nightjar.mast.detection.analyzers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.fixtures.TestIds
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogAnalyzer
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogState
import dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.RecentRow
import dev.nightjar.mast.detection.analyzers.cloned_cell.ClonedCellAnalyzer
import dev.nightjar.mast.detection.analyzers.cloned_cell.ClonedCellState
import dev.nightjar.mast.detection.analyzers.cloned_cell.Sighting
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellAnalyzer
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.LocationInconsistentCellState
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.TowerId
import dev.nightjar.mast.detection.analyzers.location_inconsistent_cell.TowerPlace
import dev.nightjar.mast.detection.analyzers.lonesome_cell.CellId
import dev.nightjar.mast.detection.analyzers.lonesome_cell.LonesomeCellAnalyzer
import dev.nightjar.mast.detection.analyzers.lonesome_cell.LonesomeCellState
import dev.nightjar.mast.detection.analyzers.lonesome_cell.SibSeen
import dev.nightjar.mast.detection.analyzers.network_downgrade.simContext
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryAnalyzer
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import nightjar.contract.v1.SystemInfoObserved
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * The once-per-X memory of the cloned cell, carrier remote management log, lonesome cell and
 * location inconsistent cell analyzers over a lane reset, a lost SIM context and a restart of the
 * phone. Each test drives the analyzer as the runner does: a reset keeps what the analyzer exports
 * as history and drops the rest (see the analyzer runner), and the next event runs on that state.
 * The control of each test runs the same events on a state with no history and finds the repeat.
 */
class AnalyzerHistorySurvivalTest {
    private var seq = 0L
    private val garbage = byteArrayOf(9, 9, 9, 9)

    /** One lane of one analyzer, with the reset of the analyzer runner. */
    private class Run<A>(private val analyzer: A, initial: ByteArray? = null) where A : Analyzer, A : HistoryAnalyzer {
        var state: ByteArray = initial ?: analyzer.initialState()

        /** The SIM context of the next steps. A reset keeps it, as the context stage does. */
        var context = simContext()

        fun feed(vararg events: NormalizedEvent): List<Finding> {
            val made = mutableListOf<Finding>()
            for (event in events) {
                val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
                state = step.state
                made += step.findings
            }
            return made
        }

        fun tick(nowNs: Long): List<Finding> {
            val step = analyzer.onTick(context, state, nowNs)
            state = step.state
            return step.findings
        }

        /** A lane reset: the history of the analyzer stays and the machine state goes. */
        fun reset() {
            state = analyzer.exportHistory(state)?.let(analyzer::importHistory) ?: analyzer.initialState()
        }

        /** The history bytes of the state now. */
        fun history(): ByteArray? = analyzer.exportHistory(state)
    }

    private fun base(atNs: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = WALL_MS + atNs / 1_000_000L,
    )

    private fun lteCell(atNs: Long, cellId: Long, pci: Int = 17, tac: Int = TAC, neighbourCount: Int = 0) = base(atNs).copy(
        cell_observed = CellObserved(
            cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = tac, cell_id = cellId, pci = pci, arfcn = 1300),
            serving = true,
            registered = true,
            rsrp = -90,
            rsrq = Int.MIN_VALUE,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
            neighbour_count = neighbourCount,
        ),
    )

    // Cloned cell.

    private fun cloned(): Run<ClonedCellAnalyzer> = Run(ClonedCellAnalyzer())

    @Test
    fun `cloned cell reports a tower once per window over a lane reset`() {
        val run = cloned()
        run.feed(lteCell(T0, TOWER_A, pci = 10))
        assertThat(run.feed(lteCell(T0 + SECOND, TOWER_A, pci = 20))).hasSize(1)

        run.reset()
        // The tower changes channel again right after the reset: the finding of before still holds.
        val after = run.feed(lteCell(T0 + 10 * SECOND, TOWER_A, pci = 30), lteCell(T0 + 20 * SECOND, TOWER_A, pci = 40))
        assertThat(after).isEmpty()

        // Control: the same two events on a state with no history give a second finding.
        val control = cloned()
        assertThat(control.feed(lteCell(T0 + 10 * SECOND, TOWER_A, pci = 30), lteCell(T0 + 20 * SECOND, TOWER_A, pci = 40))).hasSize(1)
    }

    @Test
    fun `cloned cell does not count the time of a gap and keeps the window after a restart of the phone`() {
        val gap = cloned()
        gap.feed(lteCell(T0, TOWER_A, pci = 10), lteCell(T0 + SECOND, TOWER_A, pci = 20))
        gap.reset()
        // Five hours later on the same clock: the window goes on from where it stopped.
        assertThat(gap.feed(lteCell(T0 + 5 * HOUR, TOWER_A, pci = 30), lteCell(T0 + 5 * HOUR + SECOND, TOWER_A, pci = 40))).isEmpty()

        val restart = cloned()
        restart.feed(lteCell(T0, TOWER_A, pci = 10), lteCell(T0 + SECOND, TOWER_A, pci = 20))
        restart.reset()
        // The elapsed clock of the phone starts again at 5 seconds.
        assertThat(restart.feed(lteCell(5 * SECOND, TOWER_A, pci = 30), lteCell(15 * SECOND, TOWER_A, pci = 40))).isEmpty()
    }

    @Test
    fun `cloned cell reports again when the window of the finding ends, with no event of the old run in the evidence`() {
        val run = cloned()
        run.feed(lteCell(T0, TOWER_A, pci = 10))
        assertThat(run.feed(lteCell(T0 + SECOND, TOWER_A, pci = 20))).hasSize(1)
        // The tower is seen again with the same channel: its finding time stays.
        run.feed(lteCell(T0 + 20 * MINUTE, TOWER_A, pci = 20))
        run.reset()

        // After the reset another tower gives the history its time. The finding is 19 minutes old.
        val reset = T0 + 3 * HOUR
        run.feed(lteCell(reset, TOWER_B, pci = 5))
        val last = lteCell(reset + 12 * MINUTE, TOWER_A, pci = 40)
        val findings = run.feed(last)
        // 19 minutes (rounded down) plus 12 minutes is more than the window of 30 minutes.
        assertThat(findings).hasSize(1)
        assertThat(findings.single().evidenceSeqs).containsExactly(last.seq)
    }

    @Test
    fun `cloned cell history holds only the findings of the window, as ages with no event number`() {
        val run = cloned()
        run.feed(lteCell(T0, TOWER_A, pci = 10))
        assertThat(run.feed(lteCell(T0 + 90 * SECOND, TOWER_A, pci = 20))).hasSize(1)
        run.feed(lteCell(T0 + 200 * SECOND, TOWER_B, pci = 5))

        val history = ClonedCellState.decode(run.history()!!)
        assertThat(history.ageBased).isTrue()
        val kept = history.sightings.single()
        assertThat(kept.cellId).isEqualTo(TOWER_A)
        assertThat(kept.pci).isEqualTo(20)
        assertThat(kept.arfcn).isEqualTo(1300)
        // 110 seconds before the newest sighting, rounded down to a whole minute.
        assertThat(kept.atNs).isEqualTo(MINUTE)
        assertThat(kept.reportedAtNs).isEqualTo(MINUTE)
        assertThat(kept.seq).isEqualTo(ClonedCellState.NO_SEQ)
    }

    @Test
    fun `cloned cell history is stable, bounded and null when there is nothing to keep`() {
        val analyzer = ClonedCellAnalyzer()
        val run = cloned()
        run.feed(lteCell(T0, TOWER_A, pci = 10), lteCell(T0 + SECOND, TOWER_A, pci = 20))
        val history = run.history()!!
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)
        assertThat(analyzer.historyVersion).isEqualTo(ClonedCellAnalyzer.HISTORY_VERSION)
        assertThat(history.size).isLessThan(64 * 1024)

        // A new state, a state with no finding, broken bytes and empty bytes hold no history.
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        val noFinding = cloned()
        noFinding.feed(lteCell(T0, TOWER_A, pci = 10), lteCell(T0 + SECOND, TOWER_B, pci = 10))
        assertThat(noFinding.history()).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()

        // A finding that is older than the window holds back nothing, so it is not kept.
        val old = cloned()
        old.feed(lteCell(T0, TOWER_A, pci = 10), lteCell(T0 + SECOND, TOWER_A, pci = 20), lteCell(T0 + 31 * MINUTE, TOWER_B, pci = 5))
        assertThat(old.history()).isNull()
    }

    @Test
    fun `cloned cell state of the earlier format is read as times, and ages out of range are refused`() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.writeInt(1)
            out.writeByte(Sighting.FAMILY_LTE)
            out.writeUTF("001")
            out.writeUTF("01")
            out.writeLong(TOWER_A)
            out.writeInt(1300)
            out.writeInt(20)
            out.writeLong(TAC.toLong())
            out.writeLong(123L)
            out.writeLong(7L)
            out.writeLong(ClonedCellState.NONE)
        }
        val old = ClonedCellState.decode(bytes.toByteArray())
        assertThat(old.ageBased).isFalse()
        assertThat(old.sightings.single().atNs).isEqualTo(123L)

        val tooOld = Sighting(Sighting.FAMILY_LTE, "001", "01", TOWER_A, 1300, 20, TAC.toLong(), ClonedCellAnalyzer.CLONE_WINDOW_NS + 1L, -1L, ClonedCellState.NONE)
        assertThat(ClonedCellState.decode(ClonedCellState(listOf(tooOld), ageBased = true).encode())).isEqualTo(ClonedCellState())
        val negative = tooOld.copy(atNs = -1L)
        assertThat(ClonedCellState.decode(ClonedCellState(listOf(negative), ageBased = true).encode())).isEqualTo(ClonedCellState())
        // The same value is a valid time in a state that is not age based.
        assertThat(ClonedCellState.decode(ClonedCellState(listOf(tooOld)).encode()).sightings).containsExactly(tooOld)
    }

    // Carrier remote management log.

    private fun carrierRun(): Run<CarrierRemoteMgmtLogAnalyzer> = Run(CarrierRemoteMgmtLogAnalyzer())

    private fun session(atNs: Long, kind: CarrierMgmtSession.Kind) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        carrier_mgmt_session = CarrierMgmtSession(kind = kind, network_trusted = false),
    )

    private fun wifi(atNs: Long) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        ims_status = ImsStatus(
            registered = true,
            tech = ImsStatus.Tech.TECH_IWLAN,
            wifi_ssid_hash = TestIds.hash("wifi-a"),
            wifi_trusted = false,
        ),
    )

    @Test
    fun `carrier log makes one row per window over a lane reset and over a restart of the phone`() {
        val run = carrierRun()
        assertThat(run.feed(session(100 * SECOND, DM))).hasSize(1)
        assertThat(run.feed(session(200 * SECOND, DM))).isEmpty()
        run.reset()
        assertThat(run.feed(session(300 * SECOND, DM))).isEmpty()

        // Control: with no history the same row is made again.
        assertThat(carrierRun().feed(session(300 * SECOND, DM))).hasSize(1)

        val restart = carrierRun()
        restart.feed(session(100 * SECOND, DM))
        restart.reset()
        // The elapsed clock restarts at 5 seconds: the clock of the old run is not used.
        assertThat(restart.feed(session(5 * SECOND, DM))).isEmpty()
    }

    @Test
    fun `carrier log window goes on from the age of the row and ends at the right second`() {
        val run = carrierRun()
        run.feed(session(100 * SECOND, DM), session(200 * SECOND, DM))
        run.reset()
        // The row is 100 seconds old at the reset. The first event after the reset gives it a time.
        val first = 10_000 * SECOND
        assertThat(run.feed(session(first, DM))).isEmpty()
        // The row is 3600 seconds old at first + 3500 seconds, and one second before it is not.
        assertThat(run.feed(session(first + 3_499 * SECOND, DM))).isEmpty()
        assertThat(run.feed(session(first + 3_500 * SECOND, DM))).hasSize(1)
    }

    @Test
    fun `carrier log keeps a configuration row for its short window only`() {
        val run = carrierRun()
        assertThat(run.feed(session(100 * SECOND, CONFIG))).hasSize(1)
        run.feed(wifi(130 * SECOND))
        val kept = CarrierRemoteMgmtLogState.decode(run.history()!!)
        assertThat(kept.recent).containsExactly(RecentRow(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED, 30 * SECOND))
        // 100 seconds after the row, the minute is over and the row holds back nothing.
        run.feed(wifi(200 * SECOND))
        assertThat(run.history()).isNull()
    }

    @Test
    fun `carrier log history holds the rows as ages and drops the Wi-Fi state and the clock`() {
        val run = carrierRun()
        run.feed(session(100 * SECOND, DM), wifi(200 * SECOND))
        assertThat(CarrierRemoteMgmtLogState.decode(run.state).unfamiliarWifi).isTrue()

        val history = CarrierRemoteMgmtLogState.decode(run.history()!!)
        assertThat(history.ageBased).isTrue()
        assertThat(history.recent).containsExactly(RecentRow(CarrierRemoteMgmtLogAnalyzer.REASON_OMA_DM, 100 * SECOND))
        assertThat(history.unfamiliarWifi).isNull()
        assertThat(history.lastNs).isEqualTo(Long.MIN_VALUE)

        // A reset drops the Wi-Fi state, so a state that is not known cannot make a row untrusted.
        run.reset()
        assertThat(CarrierRemoteMgmtLogState.decode(run.state).unfamiliarWifi).isNull()
    }

    @Test
    fun `carrier log history is stable, and null for a new, empty or broken state`() {
        val analyzer = CarrierRemoteMgmtLogAnalyzer()
        val run = carrierRun()
        run.feed(session(100 * SECOND, DM))
        val history = run.history()!!
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)
        assertThat(analyzer.historyVersion).isEqualTo(CarrierRemoteMgmtLogAnalyzer.HISTORY_VERSION)
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
    }

    @Test
    fun `carrier log state of the earlier format is read as times, and ages out of range are refused`() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(2)
            out.writeInt(1)
            out.writeUTF("oma_dm_session")
            out.writeLong(55L)
            out.writeByte(0)
            out.writeLong(77L)
        }
        val old = CarrierRemoteMgmtLogState.decode(bytes.toByteArray())
        assertThat(old.ageBased).isFalse()
        assertThat(old.recent).containsExactly(RecentRow("oma_dm_session", 55L))
        assertThat(old.lastNs).isEqualTo(77L)

        val window = CarrierRemoteMgmtLogAnalyzer.ROW_WINDOW_NS
        assertThat(CarrierRemoteMgmtLogState.decode(CarrierRemoteMgmtLogState(listOf(RecentRow("oma_dm_session", window)), ageBased = true).encode()))
            .isEqualTo(CarrierRemoteMgmtLogState())
        assertThat(CarrierRemoteMgmtLogState.decode(CarrierRemoteMgmtLogState(listOf(RecentRow("oma_dm_session", -1L)), ageBased = true).encode()))
            .isEqualTo(CarrierRemoteMgmtLogState())
        // A configuration row has the short window, so an age of 60 seconds is out of range for it.
        val config = RecentRow(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED + ":123", CarrierRemoteMgmtLogAnalyzer.CONFIG_WINDOW_NS)
        assertThat(CarrierRemoteMgmtLogState.decode(CarrierRemoteMgmtLogState(listOf(config), ageBased = true).encode()))
            .isEqualTo(CarrierRemoteMgmtLogState())
    }

    @Test
    fun `carrier log window of a key follows the kind of its row`() {
        assertThat(CarrierRemoteMgmtLogAnalyzer.windowOf(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED))
            .isEqualTo(CarrierRemoteMgmtLogAnalyzer.CONFIG_WINDOW_NS)
        assertThat(CarrierRemoteMgmtLogAnalyzer.windowOf(CarrierRemoteMgmtLogAnalyzer.REASON_CONFIG_CHANGED + ":42"))
            .isEqualTo(CarrierRemoteMgmtLogAnalyzer.CONFIG_WINDOW_NS)
        assertThat(CarrierRemoteMgmtLogAnalyzer.windowOf(CarrierRemoteMgmtLogAnalyzer.REASON_OMA_DM))
            .isEqualTo(CarrierRemoteMgmtLogAnalyzer.ROW_WINDOW_NS)
        assertThat(CarrierRemoteMgmtLogAnalyzer.windowOf(CarrierRemoteMgmtLogAnalyzer.REASON_RCS_UNTRUSTED))
            .isEqualTo(CarrierRemoteMgmtLogAnalyzer.ROW_WINDOW_NS)
    }

    // Lonesome cell.

    private fun lonesome(): Run<LonesomeCellAnalyzer> = Run(LonesomeCellAnalyzer())

    private fun registered(atNs: Long) = base(atNs, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
        registration_state = RegistrationState(
            state = RegistrationState.State.STATE_REGISTERED_HOME,
            net_type = NetType.NET_TYPE_LTE,
            plmn_mcc = "001",
            plmn_mnc = "01",
            sim_present = true,
        ),
    )

    /** An empty SIB4 and an empty SIB5 of the serving cell: the tower lists no neighbour. */
    private fun emptyLists(atNs: Long, cellId: Long): Array<NormalizedEvent> = arrayOf("SIB4", "SIB5").mapIndexed { index, name ->
        base(atNs + index * SECOND, confidence = Confidence.CONFIDENCE_MEDIUM).copy(
            system_info_observed = SystemInfoObserved(
                sib = name,
                cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = TAC, cell_id = cellId, pci = 17, arfcn = 1300),
                neighbour_count = 0,
                chain_complete = true,
            ),
        )
    }.toTypedArray()

    // The watch of the analyzer starts at [at]. The blocks come 200 seconds later, after the own-change window.
    // The framework reports the cell as the serving cell: the analyzer reports only that cell.
    private fun reportEmptyLists(run: Run<LonesomeCellAnalyzer>, at: Long, cellId: Long): List<Finding> {
        val key = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = TAC, cell_id = cellId, pci = 17, arfcn = 1300)
        run.context = simContext().copy(cellKey = key, netType = NetType.NET_TYPE_LTE)
        run.feed(registered(at))
        return run.feed(*emptyLists(at + 200 * SECOND, cellId))
    }

    @Test
    fun `lonesome cell reports a serving cell once over a lane reset and over a restart of the phone`() {
        val run = lonesome()
        assertThat(reportEmptyLists(run, T0, TOWER_A)).hasSize(1)
        run.reset()
        // Same clock, later: the cell was reported before the reset.
        assertThat(reportEmptyLists(run, T0 + HOUR, TOWER_A)).isEmpty()
        // Another cell is not held back by the history.
        assertThat(reportEmptyLists(run, T0 + 2 * HOUR, TOWER_B)).hasSize(1)

        // Control: with no history the same cell is reported again.
        assertThat(reportEmptyLists(lonesome(), T0 + HOUR, TOWER_A)).hasSize(1)

        val restart = lonesome()
        reportEmptyLists(restart, T0, TOWER_A)
        restart.reset()
        // The elapsed clock starts again.
        assertThat(reportEmptyLists(restart, 10 * SECOND, TOWER_A)).isEmpty()
    }

    @Test
    fun `lonesome cell history holds the reported cells and drops the machine state`() {
        val cellA = CellId(NetType.NET_TYPE_LTE.value, "001", "01", TAC.toLong(), TOWER_A, 17, 1300)
        val cellB = cellA.copy(cellId = TOWER_B)
        val state = LonesomeCellState(
            firstEventNs = 5L,
            lastOwnChangeNs = 6L,
            openTxns = listOf(7L),
            sibs = listOf(SibSeen(4, cellB, 10L, 11L, true)),
            resetAtNs = 12L,
            sibReported = listOf(cellB, cellA),
        )
        val analyzer = LonesomeCellAnalyzer()
        val history = analyzer.exportHistory(state.encode())!!
        val back = LonesomeCellState.decode(history)
        assertThat(back).isEqualTo(LonesomeCellState(sibReported = listOf(cellB, cellA)))
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)
        assertThat(analyzer.historyVersion).isEqualTo(LonesomeCellAnalyzer.HISTORY_VERSION)
    }

    @Test
    fun `lonesome cell gives no history for machine state only, a new state or broken bytes`() {
        val analyzer = LonesomeCellAnalyzer()
        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(LonesomeCellState(firstEventNs = 5L, resetAtNs = 9L).encode())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
    }

    // Location inconsistent cell.

    private fun locationRun(initial: ByteArray? = null): Run<LocationInconsistentCellAnalyzer> = Run(LocationInconsistentCellAnalyzer(), initial)

    private fun position(atNs: Long, latE7: Int) = base(atNs, sim = -1).copy(
        position_observed = PositionObserved(
            provider = PositionObserved.Provider.PROVIDER_FUSED,
            lat_e7 = latE7,
            lon_e7 = LON,
            accuracy_m = 50,
            valid = true,
        ),
    )

    private fun learn(run: Run<LocationInconsistentCellAnalyzer>, atNs: Long, cellId: Long) {
        run.feed(position(atNs, LAT_A), lteCell(atNs + SECOND, cellId))
    }

    /** A far position and the serving tower, one second apart: a finding when the tower is due. */
    private fun far(run: Run<LocationInconsistentCellAnalyzer>, atNs: Long, cellId: Long): List<Finding> =
        run.feed(position(atNs, LAT_A + KM_45), lteCell(atNs + SECOND, cellId))

    @Test
    fun `location check reports a far tower once per interval over a lane reset`() {
        val run = locationRun()
        learn(run, T0, TOWER_A)
        val day = T0 + DAY
        assertThat(far(run, day, TOWER_A)).hasSize(1)

        run.reset()
        val reset = day + 10 * MINUTE
        assertThat(far(run, reset, TOWER_A)).isEmpty()
        // The interval of 6 hours goes on from the first event after the reset.
        assertThat(far(run, reset + 6 * HOUR - 10 * SECOND, TOWER_A)).isEmpty()
        assertThat(far(run, reset + 6 * HOUR + SECOND, TOWER_A)).hasSize(1)
    }

    @Test
    fun `location check control reports a far tower again when the history has no report`() {
        val run = locationRun()
        learn(run, T0, TOWER_A)
        far(run, T0 + DAY, TOWER_A)
        val places = LocationInconsistentCellState.decode(run.history()!!).places
        assertThat(places.single().reportedNs).isNotEqualTo(LocationInconsistentCellState.NONE)

        val noReport = LocationInconsistentCellState.decode(run.history()!!)
            .let { it.copy(places = it.places.map { place -> place.copy(reportedNs = LocationInconsistentCellState.NONE) }) }
        val control = locationRun(noReport.encode())
        assertThat(far(control, T0 + DAY + 10 * MINUTE, TOWER_A)).hasSize(1)
    }

    @Test
    fun `location check keeps the report interval over a restart of the phone`() {
        val run = locationRun()
        learn(run, T0, TOWER_A)
        assertThat(far(run, T0 + DAY, TOWER_A)).hasSize(1)
        run.reset()
        // The elapsed clock restarts at 5 seconds.
        assertThat(far(run, 5 * SECOND, TOWER_A)).isEmpty()
    }

    @Test
    fun `location check history keeps the order of the places and the age of a report`() {
        val run = locationRun()
        learn(run, T0, TOWER_A)
        learn(run, T0 + MINUTE, TOWER_B)
        learn(run, T0 + 2 * MINUTE, TOWER_C)
        // The report of tower C is one minute older than the newest event.
        assertThat(far(run, T0 + 3 * MINUTE, TOWER_C)).hasSize(1)
        run.feed(position(T0 + 4 * MINUTE, LAT_A))

        val history = LocationInconsistentCellState.decode(run.history()!!)
        assertThat(history.ageBased).isTrue()
        assertThat(history.places.map { it.tower.cellId }).containsExactly(TOWER_A, TOWER_B, TOWER_C).inOrder()
        assertThat(history.places.map { it.lastSeenNs }).containsExactly(0L, 1L, 2L).inOrder()
        // Never reported: still never reported. Reported one minute before the newest event: rounded down to a whole unit of 5 minutes.
        assertThat(history.places.map { it.reportedNs }).containsExactly(NONE, NONE, 0L).inOrder()
        assertThat(history.serving).isNull()
        assertThat(history.fix).isNull()
        assertThat(history.hops).isEmpty()
        assertThat(history.firstEventNs).isEqualTo(NONE)
        assertThat(history.flightNow).isFalse()

        // After the reset a place that is seen goes last, the others keep their order.
        run.reset()
        learn(run, T0 + HOUR, TOWER_B)
        val after = LocationInconsistentCellState.decode(run.state)
        assertThat(after.ageBased).isFalse()
        assertThat(after.places.map { it.tower.cellId }).containsExactly(TOWER_A, TOWER_C, TOWER_B).inOrder()
    }

    @Test
    fun `location check history is stable, bounded and null with no place`() {
        val analyzer = LocationInconsistentCellAnalyzer()
        val run = locationRun()
        learn(run, T0, TOWER_A)
        far(run, T0 + DAY, TOWER_A)
        val history = run.history()!!
        assertThat(analyzer.importHistory(history)).isEqualTo(history)
        assertThat(analyzer.exportHistory(analyzer.importHistory(history)!!)).isEqualTo(history)
        assertThat(analyzer.historyVersion).isEqualTo(LocationInconsistentCellAnalyzer.HISTORY_VERSION)
        assertThat(history.size).isLessThan(64 * 1024)

        // Another far position 59 seconds later moves the age of the report by less than one unit, so
        // the history has the same bytes and is not written again.
        run.feed(position(T0 + DAY + MINUTE, LAT_A + KM_45))
        assertThat(analyzer.exportHistory(run.state)).isEqualTo(history)

        assertThat(analyzer.exportHistory(analyzer.initialState())).isNull()
        assertThat(analyzer.exportHistory(garbage)).isNull()
        assertThat(analyzer.exportHistory(ByteArray(0))).isNull()
        assertThat(analyzer.importHistory(garbage)).isNull()
    }

    @Test
    fun `location check history of the earlier format still gives the learned places`() {
        // The earlier history: format 1, a place with the times set to 0.
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(1)
            out.writeLong(NONE)
            out.writeLong(NONE)
            out.writeBoolean(false)
            out.writeBoolean(false)
            out.writeLong(-1L)
            out.writeLong(NONE)
            out.writeBoolean(false)
            out.writeInt(0)
            out.writeBoolean(false)
            out.writeInt(1)
            out.writeInt(NetType.NET_TYPE_LTE.value)
            out.writeUTF("001")
            out.writeUTF("01")
            out.writeLong(TAC.toLong())
            out.writeLong(TOWER_A)
            out.writeInt(LAT_A)
            out.writeInt(LON)
            out.writeInt(3)
            out.writeLong(0L)
            out.writeLong(0L)
        }
        val analyzer = LocationInconsistentCellAnalyzer()
        val old = LocationInconsistentCellState.decode(bytes.toByteArray())
        assertThat(old.ageBased).isFalse()
        assertThat(old.places.single().fixes).isEqualTo(3)

        val history = LocationInconsistentCellState.decode(analyzer.exportHistory(bytes.toByteArray())!!)
        assertThat(history.ageBased).isTrue()
        assertThat(history.places.single().tower).isEqualTo(TowerId(NetType.NET_TYPE_LTE.value, "001", "01", TAC.toLong(), TOWER_A))
        assertThat(history.places.single().fixes).isEqualTo(3)
        assertThat(history.places.single().latE7).isEqualTo(LAT_A)
    }

    @Test
    fun `location check refuses ages that are out of range`() {
        val tower = TowerId(NetType.NET_TYPE_LTE.value, "001", "01", TAC.toLong(), TOWER_A)
        val place = TowerPlace(tower, LAT_A, LON, 2, lastSeenNs = 0L, reportedNs = LocationInconsistentCellAnalyzer.REPORT_INTERVAL_NS)
        val valid = LocationInconsistentCellState(places = listOf(place), ageBased = true)
        assertThat(LocationInconsistentCellState.decode(valid.encode())).isEqualTo(valid)
        for (bad in listOf(place.copy(reportedNs = LocationInconsistentCellAnalyzer.REPORT_INTERVAL_NS + 1L), place.copy(reportedNs = -1L), place.copy(lastSeenNs = -1L))) {
            assertThat(LocationInconsistentCellState.decode(LocationInconsistentCellState(places = listOf(bad), ageBased = true).encode()))
                .isEqualTo(LocationInconsistentCellState())
        }
        // A state in use holds times, so the same values are valid there.
        val inUse = LocationInconsistentCellState(places = listOf(place.copy(lastSeenNs = -1L)))
        assertThat(LocationInconsistentCellState.decode(inUse.encode())).isEqualTo(inUse)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val MINUTE = 60L * SECOND
        const val HOUR = 60L * MINUTE
        const val DAY = 24L * HOUR
        const val T0 = 1_000L * SECOND
        const val WALL_MS = 1_795_210_000_000L
        const val NONE = Long.MIN_VALUE
        const val TAC = 4660
        const val TOWER_A = 0x3001L
        const val TOWER_B = 0x3002L
        const val TOWER_C = 0x3003L
        const val LAT_A = 125_000_000
        const val LON = 770_000_000
        const val KM_45 = 4_050_000
        val DM = CarrierMgmtSession.Kind.KIND_OMA_DM
        val CONFIG = CarrierMgmtSession.Kind.KIND_CARRIER_CONFIG_PUSH
    }
}
