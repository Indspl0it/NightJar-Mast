package dev.nightjar.mast.core.api.finding

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

class FindingFormatArgTest {

    @Test
    fun countAcceptsZeroAndTheLargestPlainNumber() {
        assertThat(FindingFormatArg.Count(0).formatValue).isEqualTo(0L)
        assertThat(FindingFormatArg.Count(FindingFormatArg.MAX_PLAIN_NUMBER).formatValue)
            .isEqualTo(999_999_999L)
    }

    @Test
    fun countRefusesNegativeValues() {
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Count(-1) }
    }

    @Test
    fun plainNumbersRefuseValuesWithTenDigits() {
        // A subscriber identity, device identity or phone number has 10 or more digits.
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Count(1_000_000_000L) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Number(1_000_000_000L) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Number(-1_000_000_000L) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Number(1_010_000_000_00001L) }
    }

    @Test
    fun numberAcceptsNegativeValues() {
        assertThat(FindingFormatArg.Number(-110).formatValue).isEqualTo(-110L)
    }

    @Test
    fun decimalRefusesValuesThatAreNotFinite() {
        assertThat(FindingFormatArg.Decimal(0.25).formatValue).isEqualTo(0.25)
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Decimal(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Decimal(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Decimal(Double.NEGATIVE_INFINITY) }
    }

    @Test
    fun durationFormatsAsWholeSeconds() {
        assertThat(FindingFormatArg.Duration(0).formatValue).isEqualTo(0L)
        assertThat(FindingFormatArg.Duration(1_999).formatValue).isEqualTo(1L)
        assertThat(FindingFormatArg.Duration(FindingFormatArg.MAX_DURATION_MS).millis)
            .isEqualTo(FindingFormatArg.MAX_DURATION_MS)
    }

    @Test
    fun durationRefusesNegativeAndTooLongValues() {
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Duration(-1) }
        assertFailsWith<IllegalArgumentException> {
            FindingFormatArg.Duration(FindingFormatArg.MAX_DURATION_MS + 1)
        }
    }

    @Test
    fun networkTypeFormatsWithoutThePrefix() {
        assertThat(FindingFormatArg.NetworkType(NetType.NET_TYPE_NR_SA).formatValue).isEqualTo("NR_SA")
    }

    @Test
    fun networkTypeRefusesUnknown() {
        assertFailsWith<IllegalArgumentException> {
            FindingFormatArg.NetworkType(NetType.NET_TYPE_UNSPECIFIED)
        }
    }

    @Test
    fun maskedAcceptsOnlyTheMaskAndAtMostFourCharacters() {
        assertThat(FindingFormatArg.Masked("***0001").formatValue).isEqualTo("***0001")
        assertThat(FindingFormatArg.Masked("***1").text).isEqualTo("***1")
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("001010000000001") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("***00001") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("***") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("**0001") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Masked("***00 1") }
    }

    @Test
    fun hashedAcceptsLowercaseHexOfAllowedLength() {
        assertThat(FindingFormatArg.Hashed("0123abcd").formatValue).isEqualTo("0123abcd")
        assertThat(FindingFormatArg.Hashed("a".repeat(64)).hex).hasLength(64)
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Hashed("0123abc") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Hashed("a".repeat(65)) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Hashed("0123ABCD") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Hashed("0123abcg") }
    }

    @Test
    fun tokenAcceptsShortCodeWords() {
        assertThat(FindingFormatArg.Token("TAU").formatValue).isEqualTo("TAU")
        assertThat(FindingFormatArg.Token("a5_3").value).isEqualTo("a5_3")
        assertThat(FindingFormatArg.Token("x".repeat(32)).value).hasLength(32)
    }

    @Test
    fun tokenRefusesLongDigitRunsAndOtherCharacters() {
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Token("cell12345") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Token("") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Token("x".repeat(33)) }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Token("two words") }
        assertFailsWith<IllegalArgumentException> { FindingFormatArg.Token("a%s") }
    }

    @Test
    fun checkListAcceptsAtMostNineArguments() {
        val nine = List(FindingFormatArg.MAX_ARGS) { FindingFormatArg.Count(it.toLong()) }
        assertThat(FindingFormatArg.checkList(emptyList())).isNull()
        assertThat(FindingFormatArg.checkList(nine)).isNull()
        assertThat(FindingFormatArg.checkList(nine + FindingFormatArg.Count(9))).isNotNull()
    }
}
