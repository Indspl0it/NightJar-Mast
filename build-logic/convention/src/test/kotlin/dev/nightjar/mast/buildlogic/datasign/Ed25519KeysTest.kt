package dev.nightjar.mast.buildlogic.datasign

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class Ed25519KeysTest {
    @Test
    fun derivedPublicKeyEqualsTheKeyTheJdkMakesForTheSamePrivateKey() {
        repeat(20) {
            val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val text = Base64.getEncoder().encodeToString(pair.private.encoded)
            assertThat(Ed25519Keys.publicKeyOf(text)).isEqualTo(Base64.getEncoder().encodeToString(pair.public.encoded))
        }
    }

    @Test
    fun aPemWrappedKeyGivesTheSamePublicKeyAsPlainBase64() {
        val text = Ed25519Keys.generatePrivateKeyText()
        val pem = "-----BEGIN PRIVATE KEY-----\n${text.chunked(64).joinToString("\n")}\n-----END PRIVATE KEY-----\n"
        assertThat(Ed25519Keys.publicKeyOf(pem)).isEqualTo(Ed25519Keys.publicKeyOf(text))
    }

    @Test
    fun aSignatureMadeHereVerifiesWithTheJdkAndTamperedDataDoesNot() {
        val text = Ed25519Keys.generatePrivateKeyText()
        val data = "sample data".toByteArray()
        val signature = Ed25519Keys.sign(Ed25519Keys.parsePrivateKey(text), data)
        assertThat(signature).hasLength(Ed25519Keys.SIGNATURE_BYTES)

        val publicKey = KeyFactory.getInstance("Ed25519")
            .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(Ed25519Keys.publicKeyOf(text))))
        val jdk = Signature.getInstance("Ed25519").apply {
            initVerify(publicKey)
            update(data)
        }
        assertThat(jdk.verify(signature)).isTrue()
        assertThat(Ed25519Keys.verify(Ed25519Keys.publicKeyOf(text), data, signature)).isTrue()
        assertThat(Ed25519Keys.verify(Ed25519Keys.publicKeyOf(text), "other data".toByteArray(), signature)).isFalse()
    }

    @Test
    fun signaturesAreDeterministic() {
        val key = Ed25519Keys.parsePrivateKey(Ed25519Keys.generatePrivateKeyText())
        val data = ByteArray(1000) { it.toByte() }
        assertThat(Ed25519Keys.sign(key, data)).isEqualTo(Ed25519Keys.sign(key, data))
    }

    @Test
    fun textThatIsNotAnEd25519KeyIsRejectedWithoutEchoingIt() {
        val secret = Base64.getEncoder().encodeToString("not-a-key-just-text".toByteArray())
        val error = assertThrows(IllegalArgumentException::class.java) { Ed25519Keys.publicKeyOf(secret) }
        assertThat(error.message).doesNotContain(secret)
    }
}
