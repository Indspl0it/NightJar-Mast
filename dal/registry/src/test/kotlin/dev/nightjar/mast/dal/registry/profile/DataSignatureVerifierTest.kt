package dev.nightjar.mast.dal.registry.profile

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64

/** The Ed25519 check and the bounded asset read refuse bad input without throwing. */
class DataSignatureVerifierTest {

    private val signer = TestSigner()
    private val data = "profile bytes".toByteArray()

    @Test
    fun aValidSignatureVerifies() {
        assertThat(signer.verifier.verify(data, signer.sign(data))).isTrue()
    }

    @Test
    fun changedDataOrSignatureOrAnotherKeyFails() {
        val signature = signer.sign(data)
        assertThat(signer.verifier.verify("profile bytez".toByteArray(), signature)).isFalse()
        assertThat(signer.verifier.verify(data, signature.copyOf().also { it[0] = (it[0] + 1).toByte() })).isFalse()
        assertThat(TestSigner().verifier.verify(data, signature)).isFalse()
    }

    @Test
    fun aSignatureOfTheWrongSizeFails() {
        assertThat(signer.verifier.verify(data, ByteArray(0))).isFalse()
        assertThat(signer.verifier.verify(data, signer.sign(data) + 0.toByte())).isFalse()
        assertThat(signer.verifier.verify(data, signer.sign(data).copyOf(63))).isFalse()
    }

    @Test
    fun theKeyTextAllowsWhiteSpace() {
        val wrapped = signer.publicKeyText.chunked(16).joinToString("\n", postfix = "\n")
        val verifier = Ed25519DataVerifier.fromPublicKeyText(wrapped)
        assertThat(verifier?.verify(data, signer.sign(data))).isTrue()
    }

    @Test
    fun badKeyTextGivesNoVerifier() {
        val spki = Base64.getDecoder().decode(signer.publicKeyText)
        listOf(
            "",
            "not base64 !",
            Base64.getEncoder().encodeToString(spki.copyOf(43)),
            Base64.getEncoder().encodeToString(spki.copyOf().also { it[5] = 0x2c }),
            "A".repeat(Ed25519DataVerifier.MAX_KEY_FILE_BYTES + 4),
        ).forEach { text ->
            assertThat(Ed25519DataVerifier.fromPublicKeyText(text)).isNull()
        }
    }

    @Test
    fun boundedReadStopsAtTheLimit() {
        val exact = readBounded(ByteArrayInputStream(ByteArray(10) { it.toByte() }), 10)
        assertThat((exact as AssetRead.Bytes).bytes).hasLength(10)
        val short = readBounded(ByteArrayInputStream(ByteArray(3)), 10)
        assertThat((short as AssetRead.Bytes).bytes).hasLength(3)
        assertThat(readBounded(ByteArrayInputStream(ByteArray(11)), 10)).isEqualTo(AssetRead.TooLarge)
        assertThat((readBounded(ByteArrayInputStream(ByteArray(0)), 0) as AssetRead.Bytes).bytes).isEmpty()
        assertThat(readBounded(ByteArrayInputStream(ByteArray(1)), 0)).isEqualTo(AssetRead.TooLarge)
    }
}
