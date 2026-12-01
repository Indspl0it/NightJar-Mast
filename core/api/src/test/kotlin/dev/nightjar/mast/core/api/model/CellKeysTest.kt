package dev.nightjar.mast.core.api.model

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

class CellKeysTest {

    @Test
    fun buildsBothCanonicalForms() {
        assertThat(CellKeys.global("lte", "001", "01", 4660, 123456)).isEqualTo("lte:001-01:4660:123456")
        assertThat(CellKeys.local("nr", 632628, 501)).isEqualTo("nr:local:632628:501")
        assertThat(CellKeys.isValid("gsm:001-01:10:20")).isTrue()
        assertThat(CellKeys.isValid("lte:local:100:7")).isTrue()
        assertThat(CellKeys.isValid("wifi:001-01:10:20")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:10")).isFalse()
        assertThat(CellKeys.netTypeOf("umts:001-01:10:20")).isEqualTo("umts")
        assertFailsWith<IllegalArgumentException> { CellKeys.global("5g", "001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.local("lte", -1, 1) }
    }

    @Test
    fun acceptsTheSatelliteNetworkTypes() {
        assertThat(CellKeys.global("ntn_iot", "001", "01", 1, 2)).isEqualTo("ntn_iot:001-01:1:2")
        assertThat(CellKeys.local("ntn_nr", 3, 4)).isEqualTo("ntn_nr:local:3:4")
        assertThat(CellKeys.netTypeOf("ntn_nr:local:3:4")).isEqualTo("ntn_nr")
    }

    @Test
    fun keepsTheMncDigitCount() {
        val twoDigit = CellKeys.global("lte", "001", "01", 1, 256)
        val threeDigit = CellKeys.global("lte", "001", "001", 1, 256)

        assertThat(twoDigit).isEqualTo("lte:001-01:1:256")
        assertThat(threeDigit).isEqualTo("lte:001-001:1:256")
        assertThat(twoDigit).isNotEqualTo(threeDigit)
        assertThat(CellKeys.isValid(twoDigit)).isTrue()
        assertThat(CellKeys.isValid(threeDigit)).isTrue()
        assertThat(CellKeys.isValid("lte:1-1:1:256")).isFalse()
    }

    @Test
    fun rejectsBadMccAndMnc() {
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "1", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "0001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "00a", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "1", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "0001", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "0a", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "01\n", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "01", -1, 1) }
    }

    @Test
    fun keepsLeadingZerosAndLargeIds() {
        assertThat(CellKeys.global("gsm", "000", "00", 0, 0)).isEqualTo("gsm:000-00:0:0")
        assertThat(CellKeys.global("nr", "001", "260", 16777215, 68719476735))
            .isEqualTo("nr:001-260:16777215:68719476735")
        assertThat(CellKeys.global("lte", "001", "010", 7, 1)).isEqualTo("lte:001-010:7:1")
    }

    @Test
    fun rejectsEmptyWhitespaceSignsAndNonAsciiDigits() {
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", " 01", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "0 ", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "-1", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "+01", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "١٢٣", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("LTE", "001", "01", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.global("lte", "001", "01", 1, -1) }
    }

    @Test
    fun validatorRejectsMalformedText() {
        assertThat(CellKeys.isValid("lte:001-01:-1:256")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:1:+256")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:1:256 ")).isFalse()
        assertThat(CellKeys.isValid(" lte:001-01:1:256")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:1:256\n")).isFalse()
        assertThat(CellKeys.isValid("lte:٠٠١-01:1:256")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:1:٢٥٦")).isFalse()
        assertThat(CellKeys.isValid("NET_TYPE_LTE:001-01:1:256")).isFalse()
        assertThat(CellKeys.isValid("")).isFalse()
    }

    @Test
    fun validatorRejectsLeadingZerosInNumbers() {
        assertThat(CellKeys.isValid("lte:001-01:007:1")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:1:0256")).isFalse()
        assertThat(CellKeys.isValid("lte:001-01:00:1")).isFalse()
        assertThat(CellKeys.isValid("lte:local:0100:7")).isFalse()
        assertThat(CellKeys.isValid("lte:local:100:07")).isFalse()
        assertThat(CellKeys.toProto("lte:001-01:007:1")).isNull()
        assertThat(CellKeys.toProto("lte:local:100:07")).isNull()
    }

    @Test
    fun validatorAcceptsZeroItselfAndMccMncLeadingZeros() {
        assertThat(CellKeys.isValid("gsm:000-00:0:0")).isTrue()
        assertThat(CellKeys.isValid("lte:001-010:0:10")).isTrue()
        assertThat(CellKeys.isValid("lte:local:0:0")).isTrue()
        assertThat(CellKeys.isValid("lte:local:10:100")).isTrue()
    }

    @Test
    fun localFormIsUnchanged() {
        assertThat(CellKeys.local("lte", 100, 7)).isEqualTo("lte:local:100:7")
        assertThat(CellKeys.local("gsm", 0, 0)).isEqualTo("gsm:local:0:0")
        assertThat(CellKeys.isValid("lte:local:100:7")).isTrue()
        assertThat(CellKeys.isValid("lte:local:100")).isFalse()
        assertThat(CellKeys.isValid("lte:local:-1:7")).isFalse()
        assertThat(CellKeys.netTypeOf("lte:1-1:1:256")).isNull()
        assertFailsWith<IllegalArgumentException> { CellKeys.local("6g", 1, 1) }
        assertFailsWith<IllegalArgumentException> { CellKeys.local("lte", 1, -1) }
    }

    @Test
    fun everyNetTypeHasAKeyOrNull() {
        val expected = mapOf(
            NetType.NET_TYPE_GSM to "gsm",
            NetType.NET_TYPE_UMTS to "umts",
            NetType.NET_TYPE_LTE to "lte",
            NetType.NET_TYPE_NR_NSA to "nr",
            NetType.NET_TYPE_NR_SA to "nr",
            NetType.NET_TYPE_NTN_NB_IOT to "ntn_iot",
            NetType.NET_TYPE_NTN_NR to "ntn_nr",
            NetType.NET_TYPE_IWLAN to null,
            NetType.NET_TYPE_NONE to null,
            NetType.NET_TYPE_UNSPECIFIED to null,
        )

        assertThat(expected.keys).containsExactlyElementsIn(NetType.entries)
        expected.forEach { (type, key) -> assertThat(CellKeys.netTypeKey(type)).isEqualTo(key) }
    }

    @Test
    fun fromProtoGivesTheGlobalForm() {
        val cell = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 4660, cell_id = 256L)

        assertThat(CellKeys.fromProto(cell)).isEqualTo("lte:001-01:4660:256")
    }

    @Test
    fun fromProtoReadsTheAreaCodeAsUnsigned() {
        val cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = -1, cell_id = 1L)

        assertThat(CellKeys.fromProto(cell)).isEqualTo("gsm:001-01:4294967295:1")
    }

    @Test
    fun fromProtoGivesTheLocalFormWithoutANetwork() {
        val cell = CellKey(net_type = NetType.NET_TYPE_NR_NSA, arfcn = 632628, pci = 501)

        assertThat(CellKeys.fromProto(cell)).isEqualTo("nr:local:632628:501")
    }

    @Test
    fun fromProtoGivesNullWhenTheCellHasNoKey() {
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_IWLAN, mcc = "001", mnc = "01"))).isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_UNSPECIFIED, arfcn = 1, pci = 1))).isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "1", mnc = "01"))).isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = ""))).isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", cell_id = -1L)))
            .isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_LTE, arfcn = 1))).isNull()
        assertThat(CellKeys.fromProto(CellKey(net_type = NetType.NET_TYPE_LTE, arfcn = -1, pci = 1))).isNull()
    }

    @Test
    fun toProtoParsesBothForms() {
        val global = CellKeys.toProto("lte:001-010:4660:256")
        assertThat(global?.net_type).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(global?.mcc).isEqualTo("001")
        assertThat(global?.mnc).isEqualTo("010")
        assertThat(global?.tac_or_lac).isEqualTo(4660)
        assertThat(global?.cell_id).isEqualTo(256L)
        assertThat(global?.ntn).isFalse()

        val local = CellKeys.toProto("ntn_nr:local:3:4")
        assertThat(local?.net_type).isEqualTo(NetType.NET_TYPE_NTN_NR)
        assertThat(local?.arfcn).isEqualTo(3)
        assertThat(local?.pci).isEqualTo(4)
        assertThat(local?.mcc).isEmpty()
        assertThat(local?.ntn).isTrue()

        assertThat(CellKeys.toProto("nr:001-260:1:2")?.net_type).isEqualTo(NetType.NET_TYPE_NR_SA)
    }

    @Test
    fun toProtoGivesNullForInvalidOrOversizedKeys() {
        assertThat(CellKeys.toProto("NET_TYPE_LTE:001-01:1:256")).isNull()
        assertThat(CellKeys.toProto("lte:001-01:4294967296:1")).isNull()
        assertThat(CellKeys.toProto("lte:001-01:1:9223372036854775808")).isNull()
        assertThat(CellKeys.toProto("lte:local:2147483648:1")).isNull()
        assertThat(CellKeys.toProto("")).isNull()
    }

    @Test
    fun keysRoundTripThroughTheContract() {
        listOf(
            "gsm:001-01:10:20",
            "umts:001-001:65535:268435455",
            "lte:001-01:4294967295:268435455",
            "nr:001-260:16777215:68719476735",
            "ntn_iot:001-01:1:2",
            "lte:local:100:7",
        ).forEach { key ->
            val cell = checkNotNull(CellKeys.toProto(key)) { key }
            assertThat(CellKeys.fromProto(cell)).isEqualTo(key)
        }
    }
}
