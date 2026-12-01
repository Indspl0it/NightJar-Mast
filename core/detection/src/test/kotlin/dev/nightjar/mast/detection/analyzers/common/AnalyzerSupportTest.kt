package dev.nightjar.mast.detection.analyzers.common

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import org.junit.Test

class AnalyzerSupportTest {
    @Test
    fun `confidence ranks order high over medium over low over unknown`() {
        assertThat(AnalyzerSupport.rank(Confidence.CONFIDENCE_HIGH)).isEqualTo(3)
        assertThat(AnalyzerSupport.rank(Confidence.CONFIDENCE_MEDIUM)).isEqualTo(2)
        assertThat(AnalyzerSupport.rank(Confidence.CONFIDENCE_LOW)).isEqualTo(1)
        assertThat(AnalyzerSupport.rank(Confidence.CONFIDENCE_UNSPECIFIED)).isEqualTo(0)
    }

    @Test
    fun `saturating math clamps instead of wrapping`() {
        assertThat(AnalyzerSupport.saturatingSub(10L, 3L)).isEqualTo(7L)
        assertThat(AnalyzerSupport.saturatingSub(Long.MAX_VALUE, Long.MIN_VALUE)).isEqualTo(Long.MAX_VALUE)
        assertThat(AnalyzerSupport.saturatingSub(Long.MIN_VALUE, 1L)).isEqualTo(Long.MIN_VALUE)
        assertThat(AnalyzerSupport.saturatingAdd(2L, 3L)).isEqualTo(5L)
        assertThat(AnalyzerSupport.saturatingAdd(Long.MAX_VALUE, 1L)).isEqualTo(Long.MAX_VALUE)
        assertThat(AnalyzerSupport.saturatingAdd(Long.MIN_VALUE, -1L)).isEqualTo(Long.MIN_VALUE)
    }

    @Test
    fun `cell IDs out of range or sentinels are not valid`() {
        fun key(type: NetType, id: Long) = CellKey(net_type = type, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = id)
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_LTE, 256L))).isTrue()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_NR_SA, AnalyzerSupport.MAX_NCI))).isTrue()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_LTE, AnalyzerSupport.MAX_ECI + 1))).isFalse()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_NR_NSA, 0L))).isFalse()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_LTE, Long.MAX_VALUE))).isFalse()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_LTE, -1L))).isFalse()
        assertThat(AnalyzerSupport.hasValidCellId(key(NetType.NET_TYPE_UNSPECIFIED, 5L))).isFalse()
    }

    @Test
    fun `network codes must be digits of the right length`() {
        assertThat(AnalyzerSupport.hasValidPlmn("001", "01")).isTrue()
        assertThat(AnalyzerSupport.hasValidPlmn("001", "001")).isTrue()
        assertThat(AnalyzerSupport.hasValidPlmn("01", "01")).isFalse()
        assertThat(AnalyzerSupport.hasValidPlmn("001", "1")).isFalse()
        assertThat(AnalyzerSupport.hasValidPlmn("00a", "01")).isFalse()
    }

    @Test
    fun `a cluster key never throws`() {
        assertThat(AnalyzerSupport.clusterKeyOf(null)).isNull()
        assertThat(AnalyzerSupport.clusterKeyOf(CellKey(net_type = NetType.NET_TYPE_UNSPECIFIED))).isNull()
        assertThat(AnalyzerSupport.clusterKeyOf(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 4660, cell_id = 256L)))
            .isNotNull()
    }

    @Test
    fun `a full open transaction list forgets the oldest, never the newest`() {
        val full = (1L..16L).toList()
        val next = AnalyzerSupport.addOpenTxn(full, 17L, 16)
        assertThat(next).hasSize(16)
        assertThat(next.last()).isEqualTo(17L)
        assertThat(next).doesNotContain(1L)
        // A transaction seen again moves to the newest place, once.
        assertThat(AnalyzerSupport.addOpenTxn(listOf(1L, 2L), 1L, 16)).containsExactly(2L, 1L).inOrder()
        assertThat(AnalyzerSupport.addOpenTxn(emptyList(), 5L, 0)).containsExactly(5L)
    }

    @Test
    fun `an open transaction counts only within the bound after the last enforcement event`() {
        val none = Long.MIN_VALUE
        val last = 1_000_000_000_000L
        val bound = AnalyzerSupport.OPEN_TXN_MAX_AGE_NS
        assertThat(AnalyzerSupport.openTxnActive(listOf(1L), last, none, last + bound)).isTrue()
        assertThat(AnalyzerSupport.openTxnActive(listOf(1L), last, none, last + bound + 1)).isFalse()
        assertThat(AnalyzerSupport.openTxnActive(emptyList(), last, none, last)).isFalse()
        assertThat(AnalyzerSupport.openTxnActive(listOf(1L), none, none, last)).isFalse()
        // An event a little after the check (out of order) still counts.
        assertThat(AnalyzerSupport.openTxnActive(listOf(1L), last, none, last - 1)).isTrue()
    }
}
