package dev.nightjar.mast.dal.api.plugin

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test

/** Checks the text form of a journal transaction ID. */
class TxnIdTest {
    @Test
    fun zeroRoundTrips() {
        assertThat(TxnId(0L).toText()).isEqualTo("0")
        assertThat(TxnId.parse("0")).isEqualTo(TxnId(0L))
    }

    @Test
    fun longMaxRoundTrips() {
        assertThat(TxnId(Long.MAX_VALUE).toText()).isEqualTo("9223372036854775807")
        assertThat(TxnId.parse("9223372036854775807")).isEqualTo(TxnId(Long.MAX_VALUE))
    }

    @Test
    fun oneAboveLongMaxIsANegativeLongAndPrintsUnsigned() {
        val id = TxnId(Long.MIN_VALUE)
        assertThat(id.toText()).isEqualTo("9223372036854775808")
        assertThat(TxnId.parse("9223372036854775808")).isEqualTo(id)
    }

    @Test
    fun unsignedMaxRoundTrips() {
        val id = TxnId(-1L)
        assertThat(id.toText()).isEqualTo("18446744073709551615")
        assertThat(TxnId.parse("18446744073709551615")).isEqualTo(id)
    }

    @Test
    fun everyToTextParsesBack() {
        listOf(0L, 1L, 42L, Long.MAX_VALUE, Long.MIN_VALUE, -2L, -1L).forEach { value ->
            assertWithMessage("value %s", value).that(TxnId.parse(TxnId(value).toText())).isEqualTo(TxnId(value))
        }
    }

    @Test
    fun badTextIsRefused() {
        val bad = listOf(
            "",
            " ",
            "+1",
            "-1",
            " 1",
            "1 ",
            "1 2",
            "0x10",
            "1.0",
            "1e3",
            "abc",
            "01",
            "00",
            "\u0661", // Arabic-Indic digit one
            "18446744073709551616", // one above the unsigned maximum
            "99999999999999999999999",
        )
        bad.forEach { text ->
            assertWithMessage("text \"%s\"", text).that(TxnId.parse(text)).isNull()
        }
    }
}
