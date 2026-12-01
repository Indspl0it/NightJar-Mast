package dev.nightjar.mast.dal.registry.probe.checks

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Evidence text never carries an identifier, a control character or unbounded length. */
class EvidenceTest {

    @Test
    fun longDigitRunsAreMaskedAndShortOnesKept() {
        assertThat(Evidence.clean("imsi 001010000000001 seen")).isEqualTo("imsi ***...0001 seen")
        assertThat(Evidence.clean("123456789")).isEqualTo("123456789")
        assertThat(Evidence.clean("1234567890")).isEqualTo("***...7890")
        assertThat(Evidence.clean("TEST.MODEM.1.0-00042")).isEqualTo("TEST.MODEM.1.0-00042")
    }

    @Test
    fun runsAtTheEndAndSeveralRunsAreMasked() {
        assertThat(Evidence.clean("a 11111111112222 b 33333333334444"))
            .isEqualTo("a ***...2222 b ***...4444")
    }

    @Test
    fun nullBlankAndUnprintableTextGiveNull() {
        assertThat(Evidence.clean(null)).isNull()
        assertThat(Evidence.clean("")).isNull()
        assertThat(Evidence.clean("   ")).isNull()
        assertThat(Evidence.clean("\u0000\u0001")).isNull()
        assertThat(Evidence.cleanOr(null, "fallback")).isEqualTo("fallback")
    }

    @Test
    fun controlAndNonAsciiCharactersAreReplaced() {
        assertThat(Evidence.clean("a\nbéc")).isEqualTo("a?b?c")
    }

    @Test
    fun lengthIsBounded() {
        val long = "x".repeat(10_000)
        val cleaned = Evidence.clean(long)
        assertThat(cleaned).hasLength(Evidence.MAX_CHARS)
        assertThat(cleaned).endsWith("...")
    }

    @Test
    fun aDigitRunAtTheCutIsNeverShownUnmasked() {
        val text = "x".repeat(Evidence.MAX_CHARS - 5) + "001010000000001"
        val cleaned = Evidence.clean(text)
        assertThat(cleaned).doesNotContain("00101")
        assertThat(cleaned!!.length).isAtMost(Evidence.MAX_CHARS)
    }

    @Test
    fun errorNameHasNoMessage() {
        val error = IllegalStateException("secret 001010000000001")
        assertThat(Evidence.errorName(error)).isEqualTo("IllegalStateException")
    }
}
