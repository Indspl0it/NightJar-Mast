package dev.nightjar.mast.store.api

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.NetType
import org.junit.Test
import nightjar.contract.v1.CellKey as ProtoCellKey

/** The store cell key forwards to the core API rules. These tests check that it does. */
class CellKeyContractTest {
    private fun cell(
        netType: NetType = NetType.NET_TYPE_LTE,
        mcc: String = "001",
        mnc: String = "01",
        tac: Int = 1,
        cid: Long = 256,
    ) = ProtoCellKey(net_type = netType, mcc = mcc, mnc = mnc, tac_or_lac = tac, cell_id = cid)

    @Test
    fun networkTypeKeysAreTheCoreList() {
        assertThat(CellKey.NET_TYPES).containsExactly("gsm", "umts", "lte", "nr", "ntn_iot", "ntn_nr")
    }

    @Test
    fun globalCellGivesTheCanonicalKeyForEveryNetType() {
        assertThat(CellKey.of(cell())).isEqualTo("lte:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_GSM))).isEqualTo("gsm:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_UMTS))).isEqualTo("umts:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_NR_SA))).isEqualTo("nr:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_NR_NSA))).isEqualTo("nr:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_NTN_NB_IOT))).isEqualTo("ntn_iot:001-01:1:256")
        assertThat(CellKey.of(cell(NetType.NET_TYPE_NTN_NR))).isEqualTo("ntn_nr:001-01:1:256")
    }

    @Test
    fun mccAndMncAreKeptAsGivenAndTacIsUnsigned() {
        assertThat(CellKey.of(cell(mcc = "000", mnc = "00"))).isEqualTo("lte:000-00:1:256")
        assertThat(CellKey.of(cell(mnc = "001"))).isEqualTo("lte:001-001:1:256")
        assertThat(CellKey.of(cell(mnc = "001"))).isNotEqualTo(CellKey.of(cell(mnc = "01")))
        assertThat(CellKey.of(cell(tac = -1))).isEqualTo("lte:001-01:4294967295:256")
    }

    @Test
    fun cellWithoutGlobalIdGivesTheLocalForm() {
        assertThat(CellKey.of(ProtoCellKey(net_type = NetType.NET_TYPE_NR_SA, arfcn = 632628, pci = 501)))
            .isEqualTo("nr:local:632628:501")
        assertThat(CellKey.of(ProtoCellKey(net_type = NetType.NET_TYPE_GSM, arfcn = 0, pci = 0))).isEqualTo("gsm:local:0:0")
    }

    @Test
    fun cellsWithoutAKeyGiveNull() {
        assertThat(CellKey.of(ProtoCellKey(net_type = NetType.NET_TYPE_LTE, pci = 1))).isNull()
        assertThat(CellKey.of(ProtoCellKey(net_type = NetType.NET_TYPE_LTE, arfcn = 1))).isNull()
        assertThat(CellKey.of(ProtoCellKey(net_type = NetType.NET_TYPE_LTE))).isNull()
        assertThat(CellKey.of(cell(NetType.NET_TYPE_UNSPECIFIED))).isNull()
        assertThat(CellKey.of(cell(NetType.NET_TYPE_IWLAN))).isNull()
        assertThat(CellKey.of(cell(NetType.NET_TYPE_NONE))).isNull()
        assertThat(CellKey.of(cell(mcc = ""))).isNull()
        assertThat(CellKey.of(cell(mnc = ""))).isNull()
        assertThat(CellKey.of(cell(mcc = "1", mnc = "1"))).isNull()
        assertThat(CellKey.of(cell(cid = -1))).isNull()
    }

    @Test
    fun toProtoRebuildsCellsAndKeepsTheMncDigitCount() {
        val global = CellKey.toProto("lte:001-01:4660:123456")
        assertThat(global?.net_type).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(global?.mcc).isEqualTo("001")
        assertThat(global?.mnc).isEqualTo("01")
        assertThat(global?.tac_or_lac).isEqualTo(4660)
        assertThat(global?.cell_id).isEqualTo(123456L)
        assertThat(CellKey.toProto("gsm:001-001:1:2")?.mnc).isEqualTo("001")
        val local = CellKey.toProto("umts:local:10700:42")
        assertThat(local?.arfcn).isEqualTo(10700)
        assertThat(local?.pci).isEqualTo(42)
        assertThat(CellKey.toProto("nr:001-01:1:2")?.net_type).isEqualTo(NetType.NET_TYPE_NR_SA)
        assertThat(CellKey.toProto("ntn_nr:001-01:1:2")?.ntn).isTrue()
        assertThat(CellKey.toProto("lte:001-01:4294967295:1")?.tac_or_lac).isEqualTo(-1)
    }

    @Test
    fun keyAndContractCellRoundTrip() {
        val keys = listOf(
            "gsm:000-00:0:0", "lte:001-01:1:256", "lte:001-001:4294967295:68719476735", "nr:001-01:7:9",
            "lte:local:1850:3", "ntn_iot:001-01:5:6",
        )
        for (key in keys) {
            assertThat(CellKey.of(CellKey.toProto(key)!!)).isEqualTo(key)
        }
    }

    @Test
    fun toProtoGivesNullForInvalidKeysAndNumbersThatDoNotFit() {
        val bad = listOf(
            "", "lte", "wifi:001-01:1:2", "lte:1-1:1:2", "lte:001-01:1", "lte:local:1", "lte:001-01:-1:2",
            "lte:001-01:4294967296:1", "lte:001-01:1:9223372036854775808", "lte:local:2147483648:1", "lte:local:1:2147483648",
        )
        for (key in bad) {
            assertThat(CellKey.toProto(key)).isNull()
        }
    }
}
