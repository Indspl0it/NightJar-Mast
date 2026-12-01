package dev.nightjar.mast.core.api.security

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class MaskingTest {

    private fun dots(n: Int) = Masking.MASK_CHAR.toString().repeat(n)

    @Test
    fun imsiKeepsMccMncAndTheLastThreeDigits() {
        assertThat(Masking.imsi("001010000000001")).isEqualTo("00101" + dots(7) + "001")
        assertThat(Masking.imsi("001010000000001", mncDigits = 3)).isEqualTo("001010" + dots(6) + "001")
        assertThat(Masking.imsi("00101000000001")).isEqualTo("00101" + dots(6) + "001")
    }

    @Test
    fun imsiWithABadShapeIsMaskedCompletely() {
        assertThat(Masking.imsi("00101000000000123")).isEqualTo(dots(17))
        assertThat(Masking.imsi("0010100000000x1")).isEqualTo(dots(15))
        assertThat(Masking.imsi("001010000000001", mncDigits = 4)).isEqualTo(dots(15))
        assertThat(Masking.imsi("00101")).isEqualTo(dots(5))
        // Six digits cannot keep 5 + 3 and still hide 4.
        assertThat(Masking.imsi("001010")).isEqualTo(dots(6))
        assertThat(Masking.imsi("")).isEqualTo("")
        assertThat(Masking.imsi(null)).isEqualTo("")
    }

    @Test
    fun imeiKeepsOnlyTheLastTwoDigits() {
        assertThat(Masking.imei("350000000000089")).isEqualTo(dots(13) + "89")
        assertThat(Masking.imei("35000000000089")).isEqualTo(dots(12) + "89")
        assertThat(Masking.imei("3500000000000089")).isEqualTo(dots(14) + "89")
    }

    @Test
    fun imeiWithABadShapeIsMaskedCompletely() {
        assertThat(Masking.imei("3500000000089")).isEqualTo(dots(13))
        assertThat(Masking.imei("35000000000008901")).isEqualTo(dots(17))
        assertThat(Masking.imei("35-000000000089")).isEqualTo(dots(15))
        assertThat(Masking.imei(null)).isEqualTo("")
    }

    @Test
    fun msisdnKeepsThePlusAndTheLastTwoDigits() {
        assertThat(Masking.msisdn("+15550000001")).isEqualTo("+" + dots(9) + "01")
        assertThat(Masking.msisdn("5550000001")).isEqualTo(dots(8) + "01")
        // Grouping characters are dropped, so the country format does not show.
        assertThat(Masking.msisdn("+1 (555) 000-0001")).isEqualTo("+" + dots(9) + "01")
        assertThat(Masking.msisdn("555.000.0001")).isEqualTo(dots(8) + "01")
    }

    @Test
    fun msisdnWithABadShapeIsMaskedCompletely() {
        assertThat(Masking.msisdn("1234")).isEqualTo(dots(4))
        assertThat(Masking.msisdn("+12345")).isEqualTo(dots(6))
        assertThat(Masking.msisdn("+1234567890123456")).isEqualTo(dots(17))
        assertThat(Masking.msisdn("555-CALL-NOW")).isEqualTo(dots(12))
        assertThat(Masking.msisdn("++15550000001")).isEqualTo(dots(13))
        assertThat(Masking.msisdn("+")).isEqualTo(dots(1))
        assertThat(Masking.msisdn(null)).isEqualTo("")
    }

    @Test
    fun msisdnOfFiveDigitsHidesThreeAndIsMaskedCompletely() {
        // 5 digits minus the 2 kept hides only 3, below the minimum of 4.
        assertThat(Masking.msisdn("12345")).isEqualTo(dots(5))
        assertThat(Masking.msisdn("123456")).isEqualTo(dots(4) + "56")
    }

    @Test
    fun iccidKeepsTheFirstSixAndTheLastTwo() {
        assertThat(Masking.iccid("891001000000000001")).isEqualTo("891001" + dots(10) + "01")
        assertThat(Masking.iccid("8910010000000000001F")).isEqualTo("891001" + dots(12) + "1F")
        assertThat(Masking.iccid("8910010000000000000001")).isEqualTo("891001" + dots(14) + "01")
    }

    @Test
    fun iccidWithABadShapeIsMaskedCompletely() {
        assertThat(Masking.iccid("89100100000000001")).isEqualTo(dots(17))
        assertThat(Masking.iccid("89100100000000000000001")).isEqualTo(dots(23))
        assertThat(Masking.iccid("8910010000F000000001")).isEqualTo(dots(20))
        assertThat(Masking.iccid("FFFFFFFFFFFFFFFFFF")).isEqualTo(dots(18))
        assertThat(Masking.iccid(null)).isEqualTo("")
    }
}
