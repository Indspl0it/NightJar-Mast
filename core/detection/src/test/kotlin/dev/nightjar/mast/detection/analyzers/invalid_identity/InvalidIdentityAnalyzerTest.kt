package dev.nightjar.mast.detection.analyzers.invalid_identity

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

// Synthetic identities only: test network 001-01 and the made-up home network 999-99.

class InvalidIdentityAnalyzerTest {
    private val analyzer = InvalidIdentityAnalyzer { BundledAnalyzers.text("invalid-identity") }
    private val nonTestSim: SimContext = replaySimContext().copy(homePlmn = Plmn("999", "99"))

    private fun key(
        net: NetType = NetType.NET_TYPE_LTE,
        mcc: String = "999",
        area: Int = 1,
        cellId: Long = 256,
    ): CellKey = CellKey(net_type = net, mcc = mcc, mnc = "99", tac_or_lac = area, cell_id = cellId, pci = 1)

    private fun observed(cell: CellKey, seq: Long = 1, serving: Boolean = true): NormalizedEvent = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = NOW,
        sim = 0,
        confidence = Confidence.CONFIDENCE_HIGH,
        ts_wall_ms = WALL_MS,
        cell_observed = CellObserved(cell = cell, serving = serving),
    )

    private fun step(
        cell: CellKey,
        ctx: SimContext = nonTestSim,
        state: ByteArray = analyzer.initialState(),
        nowNs: Long = NOW,
    ): AnalyzerStep = analyzer.onEvent(observed(cell), ctx, state, nowNs)

    private fun reasonOf(cell: CellKey, ctx: SimContext = nonTestSim): String? =
        step(cell, ctx).findings.singleOrNull()?.reason

    @Test
    fun `no state has a time deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), NOW)).isNull()
        val reported = step(key()).state
        assertThat(analyzer.nextDeadlineNs(reported, NOW)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(7, 7, 7), NOW)).isNull()
    }

    @Test
    fun `the descriptor binds to this class with its ID and version`() {
        val compiled = BundledAnalyzers.compile("invalid-identity", mapOf(InvalidIdentityAnalyzer.ID to analyzer))

        assertThat(compiled.id).isEqualTo(analyzer.descriptor.id)
        assertThat(analyzer.descriptor.version).isEqualTo(InvalidIdentityAnalyzer.VERSION)
        assertThat(analyzer.meta.id).isEqualTo(InvalidIdentityAnalyzer.ID)
    }

    @Test
    fun `an unreadable descriptor fails as a runtime exception`() {
        val broken = InvalidIdentityAnalyzer { throw java.io.IOException("missing asset") }

        assertFailsWith<IllegalStateException> { broken.descriptor }
    }

    @Test
    fun `the test network on a SIM that is not a test SIM is reported`() {
        val finding = step(key(mcc = "001")).findings.single()

        assertThat(finding.reason).isEqualTo("test_plmn")
        assertThat(finding.evidenceSeqs).containsExactly(1L)
        assertThat(finding.clusterKey).isNotEqualTo("none")
        assertThat(finding.phenomenon).isEqualTo(InvalidIdentityAnalyzer.PHENOMENON)
        assertThat(finding.tsEpochMs).isEqualTo(WALL_MS)
    }

    @Test
    fun `the test network on a test SIM or with an unknown home network is not reported`() {
        assertThat(reasonOf(key(mcc = "001"), replaySimContext())).isNull()
        assertThat(reasonOf(key(mcc = "001"), nonTestSim.copy(homePlmn = null))).isNull()
    }

    @Test
    fun `a country code outside the list or not three digits is unknown`() {
        assertThat(reasonOf(key(mcc = "123"))).isEqualTo("unknown_mcc")
        assertThat(reasonOf(key(mcc = "40A"))).isEqualTo("unknown_mcc")
        assertThat(reasonOf(key(mcc = "4040"))).isEqualTo("unknown_mcc")
        assertThat(reasonOf(key(mcc = "404"))).isNull()
    }

    @Test
    fun `reserved area codes depend on the network type`() {
        assertThat(reasonOf(key(area = 0))).isEqualTo("reserved_tac")
        assertThat(reasonOf(key(area = 0xFFFE))).isEqualTo("reserved_tac")
        assertThat(reasonOf(key(area = 0xFFFF))).isEqualTo("reserved_tac")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NR_SA, area = 0xFF_FFFE))).isEqualTo("reserved_tac")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NR_NSA, area = 0xFF_FFFF))).isEqualTo("reserved_tac")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NR_SA, area = 0xFFFE))).isNull()
        assertThat(reasonOf(key(net = NetType.NET_TYPE_GSM, area = 0xFFFE, cellId = 40))).isEqualTo("reserved_lac")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_UMTS, area = 0, cellId = 40))).isEqualTo("reserved_lac")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_GSM, area = 0xFFFF, cellId = 40))).isNull()
    }

    @Test
    fun `cell IDs of 0 or above the range of the network type are reported`() {
        assertThat(reasonOf(key(cellId = 0))).isEqualTo("zero_cell_id")
        assertThat(reasonOf(key(cellId = LTE_LIMIT))).isEqualTo("cell_id_out_of_range")
        assertThat(reasonOf(key(cellId = LTE_LIMIT - 1))).isNull()
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NR_SA, cellId = NR_LIMIT))).isEqualTo("cell_id_out_of_range")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NR_SA, cellId = NR_LIMIT - 1))).isNull()
        assertThat(reasonOf(key(net = NetType.NET_TYPE_GSM, cellId = GSM_LIMIT))).isEqualTo("cell_id_out_of_range")
        assertThat(reasonOf(key(net = NetType.NET_TYPE_UMTS, cellId = LTE_LIMIT))).isEqualTo("cell_id_out_of_range")
        // An unsigned 64-bit value above the signed range reads as negative.
        assertThat(reasonOf(key(cellId = -1L))).isEqualTo("cell_id_out_of_range")
    }

    @Test
    fun `the first reason in check order wins`() {
        assertThat(reasonOf(key(mcc = "001", area = 0, cellId = 0))).isEqualTo("test_plmn")
        assertThat(reasonOf(key(area = 0, cellId = 0))).isEqualTo("reserved_tac")
    }

    @Test
    fun `network types without ranges are not checked for area and cell ID`() {
        assertThat(reasonOf(key(net = NetType.NET_TYPE_IWLAN, area = 0, cellId = 0))).isNull()
        assertThat(reasonOf(key(net = NetType.NET_TYPE_NTN_NR, area = 0, cellId = 0))).isNull()
    }

    @Test
    fun `a cell without a global identity, a neighbour cell and another event are not checked`() {
        assertThat(reasonOf(key(mcc = "", area = 0, cellId = 0))).isNull()
        val neighbourEvent = observed(key(mcc = "123"), serving = false)
        val neighbour = analyzer.onEvent(neighbourEvent, nonTestSim, analyzer.initialState(), NOW)
        assertThat(neighbour.findings).isEmpty()
        val other = analyzer.onEvent(NormalizedEvent(seq = 2), nonTestSim, analyzer.initialState(), NOW)
        assertThat(other.findings).isEmpty()
    }

    @Test
    fun `the same cell is reported once per interval and again after it`() {
        val first = step(key(mcc = "123"))
        val repeat = step(key(mcc = "123"), state = first.state, nowNs = NOW + SECOND)
        val later = step(key(mcc = "123"), state = first.state, nowNs = AFTER_INTERVAL)
        val otherCell = step(key(mcc = "123", cellId = 257), state = first.state, nowNs = NOW + SECOND)

        assertThat(first.findings).hasSize(1)
        assertThat(repeat.findings).isEmpty()
        assertThat(repeat.state).isEqualTo(first.state)
        assertThat(later.findings).hasSize(1)
        assertThat(otherCell.findings).hasSize(1)
    }

    @Test
    fun `a report with a later time than now still counts as recent`() {
        val first = step(key(mcc = "123"), nowNs = AFTER_INTERVAL)

        assertThat(step(key(mcc = "123"), state = first.state, nowNs = NOW).findings).isEmpty()
    }

    @Test
    fun `the state keeps at most the newest entries`() {
        var state = analyzer.initialState()
        for (i in 1..ReportedCells.MAX_ENTRIES + 4) {
            state = step(key(mcc = "123", cellId = i.toLong()), state = state).state
        }

        val reported = ReportedCells.decode(state)
        assertThat(reported.entries).hasSize(ReportedCells.MAX_ENTRIES)
        // Cells 1 to 4 were the oldest and are gone.
        assertThat(reported.entries.first().cell).endsWith(":5")
        assertThat(reported.entries.last().cell).endsWith(":${ReportedCells.MAX_ENTRIES + 4}")
    }

    @Test
    fun `the state round-trips and a state that does not parse starts empty`() {
        val cells = ReportedCells.EMPTY.with("LTE:999-99:1:256", InvalidReason.UNKNOWN_MCC, NOW)
        assertThat(ReportedCells.decode(cells.encode())).isEqualTo(cells)

        val encoded = cells.encode()
        assertThat(ReportedCells.decode(byteArrayOf())).isEqualTo(ReportedCells.EMPTY)
        assertThat(ReportedCells.decode(byteArrayOf(9))).isEqualTo(ReportedCells.EMPTY)
        assertThat(ReportedCells.decode(encoded.copyOf(encoded.size - 1))).isEqualTo(ReportedCells.EMPTY)
        assertThat(ReportedCells.decode(encoded + byteArrayOf(0))).isEqualTo(ReportedCells.EMPTY)
        val badReason = encoded.copyOf().also { it[REASON_OFFSET] = 99 }
        assertThat(ReportedCells.decode(badReason)).isEqualTo(ReportedCells.EMPTY)
        val tooMany = encoded.copyOf().also { it[1] = (ReportedCells.MAX_ENTRIES + 1).toByte() }
        assertThat(ReportedCells.decode(tooMany)).isEqualTo(ReportedCells.EMPTY)
    }

    @Test
    fun `a broken state never throws and the cell is reported`() {
        val result = step(key(mcc = "123"), state = byteArrayOf(1, 7, 0))

        assertThat(result.findings).hasSize(1)
        assertThat(ReportedCells.decode(result.state).entries).hasSize(1)
    }

    @Test
    fun `a tick changes nothing`() {
        val state = step(key(mcc = "123")).state

        assertThat(analyzer.onTick(nonTestSim, state, AFTER_INTERVAL).state).isEqualTo(state)
    }

    private companion object {
        const val NOW: Long = 1_000_000_000_000L
        const val SECOND: Long = 1_000_000_000L
        const val AFTER_INTERVAL: Long = NOW + ReportedCells.REPORT_INTERVAL_NS
        const val WALL_MS: Long = 1_700_001_000_000L
        const val LTE_LIMIT: Long = 268_435_456L // 2^28
        const val NR_LIMIT: Long = 68_719_476_736L // 2^36
        const val GSM_LIMIT: Long = 65_536L // 2^16

        // Format byte, count byte, then the time (8 bytes) of the first entry.
        const val REASON_OFFSET: Int = 10
    }
}
