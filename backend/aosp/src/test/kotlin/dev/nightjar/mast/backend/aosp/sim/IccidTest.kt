package dev.nightjar.mast.backend.aosp.sim

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.security.GeneralSecurityException

class IccidTest {

    private val hasher = TestIccidHasher()

    @Test
    fun normalizeRemovesSpacesAndDashesAndUpperCasesLetters() {
        assertThat(Iccid.normalize("8900 1012-3456 7890 123f")).isEqualTo("8900101234567890123F")
    }

    @Test
    fun normalizeAcceptsEighteenToTwentyTwoCharacters() {
        assertThat(Iccid.normalize("890010123456789012")).isEqualTo("890010123456789012")
        assertThat(Iccid.normalize("8900101234567890123456")).isEqualTo("8900101234567890123456")
    }

    @Test
    fun normalizeRejectsValuesThatAreNotAnIccid() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "89001012345678901", // 17 characters
            "89001012345678901234567", // 23 characters
            "8900101234567890123G",
            "89001012345678901\n23",
            "00000000000000000000",
            "FFFFFFFFFFFFFFFFFFFF",
            "ffffffffffffffffffff",
        )
        rejected.forEach { assertThat(Iccid.normalize(it)).isNull() }
    }

    @Test
    fun hashGivesSixteenBytesFromTheHexHash() {
        val hash = Iccid.hash(hasher, TestIccids.FIRST)

        assertThat(hash).isEqualTo(hasher.idHashOf(TestIccids.FIRST))
        assertThat(hash!!.value_.size).isEqualTo(16)
    }

    @Test
    fun hashUsesTheNormalizedIccidSoFormattingDoesNotChangeTheHash() {
        val plain = Iccid.hash(hasher, "8900101234567890123f")
        val formatted = Iccid.hash(hasher, "8900-1012 3456-7890 123F")

        assertThat(formatted).isEqualTo(plain)
        assertThat(hasher.hashedInputs).containsExactly("8900101234567890123F", "8900101234567890123F")
    }

    @Test
    fun hashOfDifferentIccidsDiffers() {
        assertThat(Iccid.hash(hasher, TestIccids.FIRST)).isNotEqualTo(Iccid.hash(hasher, TestIccids.SECOND))
    }

    @Test
    fun hashIsNullAndTheHasherIsNotCalledForAnUnusableIccid() {
        assertThat(Iccid.hash(hasher, "")).isNull()
        assertThat(Iccid.hash(hasher, null)).isNull()
        assertThat(hasher.hashedInputs).isEmpty()
    }

    @Test
    fun hashIsNullWhenTheHasherThrows() {
        hasher.failure = IllegalStateException("secret not available")

        assertThat(Iccid.hash(hasher, TestIccids.FIRST)).isNull()
    }

    @Test
    fun hashIsNullWhenTheHasherThrowsACheckedSecurityException() {
        val throwing = IccidHasher { throw GeneralSecurityException("keystore locked") }

        assertThat(Iccid.hash(throwing, TestIccids.FIRST)).isNull()
    }

    @Test
    fun hashIsNullWhenTheHasherReturnsSomethingOtherThanAThirtyTwoCharacterHexHash() {
        val outputs = listOf(
            "",
            "abc",
            "0123456789abcdef0123456789abcde", // 31 characters
            "0123456789abcdef0123456789abcdef0", // 33 characters
            "0123456789abcdef0123456789abcdeg",
            TestIccids.FIRST, // the raw value must never pass as a hash
        )
        outputs.forEach { output ->
            assertThat(Iccid.hash({ output }, TestIccids.FIRST)).isNull()
        }
    }

    @Test
    fun hashAcceptsUpperCaseHex() {
        val lower = "0123456789abcdef0123456789abcdef"
        val fromUpper = Iccid.hash({ lower.uppercase() }, TestIccids.FIRST)
        val fromLower = Iccid.hash({ lower }, TestIccids.FIRST)

        assertThat(fromUpper).isEqualTo(fromLower)
    }
}
