package dev.nightjar.mast.core.api.security

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.Verification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.random.Random

class SignedDataVerifierImplTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun newKeyPair(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    private fun sign(pair: KeyPair, data: ByteArray): ByteArray =
        Signature.getInstance("Ed25519").run {
            initSign(pair.private)
            update(data)
            sign()
        }

    private fun spki(pair: KeyPair): String = Base64.getEncoder().encodeToString(pair.public.encoded)

    private fun trusted(id: String, pair: KeyPair) =
        checkNotNull(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64(id, spki(pair)))

    private fun verifier(vararg keys: SignedDataVerifierImpl.TrustedKey) =
        SignedDataVerifierImpl(keys.toList(), Dispatchers.Unconfined)

    private fun write(name: String, bytes: ByteArray): File = temp.newFile(name).apply { writeBytes(bytes) }

    private val sample = "{\"cells\":[{\"plmn\":\"001-01\",\"tac\":4660}]}".toByteArray()

    @Test
    fun anUntamperedSampleIsValidWithTheKeyId() = runTest {
        val pair = newKeyPair()
        val data = write("towers.json", sample)
        val sig = write("towers.json.sig", sign(pair, sample))

        assertThat(verifier(trusted("release", pair)).verify(data, sig)).isEqualTo(Verification.Valid("release"))
    }

    @Test
    fun aTamperedSampleIsInvalid() = runTest {
        val pair = newKeyPair()
        val tampered = sample.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val data = write("towers.json", tampered)
        val sig = write("towers.json.sig", sign(pair, sample))

        assertThat(verifier(trusted("release", pair)).verify(data, sig)).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun aTamperedSignatureIsInvalid() = runTest {
        val pair = newKeyPair()
        val bad = sign(pair, sample).also { it[3] = (it[3].toInt() xor 0x01).toByte() }
        val data = write("towers.json", sample)
        val sig = write("towers.json.sig", bad)

        assertThat(verifier(trusted("release", pair)).verify(data, sig)).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun aMissingSignatureIsInvalid() = runTest {
        val pair = newKeyPair()
        val data = write("towers.json", sample)
        val emptySig = write("empty.sig", ByteArray(0))

        val v = verifier(trusted("release", pair))

        assertThat(v.verify(data, File(temp.root, "towers.json.sig"))).isInstanceOf(Verification.Invalid::class.java)
        assertThat(v.verify(data, emptySig)).isInstanceOf(Verification.Invalid::class.java)
        assertThat(v.verifyBytes(sample, ByteArray(0))).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun aSignatureFromAnUnknownKeyIsInvalid() = runTest {
        val known = newKeyPair()
        val unknown = newKeyPair()
        val data = write("towers.json", sample)
        val sig = write("towers.json.sig", sign(unknown, sample))

        assertThat(verifier(trusted("release", known)).verify(data, sig)).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun noBuiltInKeyMeansInvalid() = runTest {
        val pair = newKeyPair()
        val data = write("towers.json", sample)
        val sig = write("towers.json.sig", sign(pair, sample))

        assertThat(verifier().verify(data, sig)).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun aSignatureOfTheWrongLengthIsInvalid() = runTest {
        val pair = newKeyPair()
        val good = sign(pair, sample)
        val data = write("towers.json", sample)
        val v = verifier(trusted("release", pair))

        assertThat(v.verify(data, write("short.sig", good.copyOf(63)))).isInstanceOf(Verification.Invalid::class.java)
        assertThat(v.verify(data, write("long.sig", good + 0.toByte()))).isInstanceOf(Verification.Invalid::class.java)
        assertThat(v.verify(data, write("text.sig", Base64.getEncoder().encode(good)))).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun aMissingDataFileOrADirectoryIsUnreadable() = runTest {
        val pair = newKeyPair()
        val sig = write("towers.json.sig", sign(pair, sample))
        val v = verifier(trusted("release", pair))

        assertThat(v.verify(File(temp.root, "absent.json"), sig)).isInstanceOf(Verification.Unreadable::class.java)
        assertThat(v.verify(temp.newFolder("dir"), sig)).isInstanceOf(Verification.Unreadable::class.java)
    }

    @Test
    fun theSecondKeyIsTriedAndReportsItsOwnId() = runTest {
        val release = newKeyPair()
        val build = newKeyPair()
        val data = write("towers.json", sample)
        val sig = write("towers.json.sig", sign(build, sample))

        val v = verifier(trusted("release", release), trusted("build", build))

        assertThat(v.verify(data, sig)).isEqualTo(Verification.Valid("build"))
        assertThat(v.keyIds).containsExactly("release", "build").inOrder()
    }

    @Test
    fun aLargeFileIsStreamedAndVerified() = runTest {
        val pair = newKeyPair()
        val big = Random(7).nextBytes(3 * 64 * 1024 + 17)
        val data = write("big.bin", big)
        val sig = write("big.bin.sig", sign(pair, big))

        assertThat(verifier(trusted("release", pair)).verify(data, sig)).isEqualTo(Verification.Valid("release"))
    }

    @Test
    fun anEmptyDataFileVerifiesWhenItsSignatureMatches() = runTest {
        val pair = newKeyPair()
        val data = write("empty.json", ByteArray(0))
        val sig = write("empty.json.sig", sign(pair, ByteArray(0)))

        assertThat(verifier(trusted("release", pair)).verify(data, sig)).isEqualTo(Verification.Valid("release"))
    }

    @Test
    fun matchesTheRfc8032TestVectors() {
        val v1 = verifier(checkNotNull(SignedDataVerifierImpl.TrustedKey.fromRaw("t1", hex(RFC_PUB_1))))
        val v2 = verifier(checkNotNull(SignedDataVerifierImpl.TrustedKey.fromRaw("t2", hex(RFC_PUB_2))))

        assertThat(v1.verifyBytes(ByteArray(0), hex(RFC_SIG_1))).isEqualTo(Verification.Valid("t1"))
        assertThat(v2.verifyBytes(hex("72"), hex(RFC_SIG_2))).isEqualTo(Verification.Valid("t2"))
        assertThat(v2.verifyBytes(hex("73"), hex(RFC_SIG_2))).isInstanceOf(Verification.Invalid::class.java)
        assertThat(v1.verifyBytes(ByteArray(0), hex(RFC_SIG_2))).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun agreesWithTheJdkOnRandomKeysAndMessages() {
        val random = Random(42)
        repeat(20) {
            val pair = newKeyPair()
            val message = random.nextBytes(random.nextInt(0, 300))
            val signature = sign(pair, message)
            val v = verifier(trusted("k", pair))

            assertThat(v.verifyBytes(message, signature)).isEqualTo(Verification.Valid("k"))
            val flipped = message.copyOf(message.size + 1)
            assertThat(v.verifyBytes(flipped, signature)).isInstanceOf(Verification.Invalid::class.java)
        }
    }

    @Test
    fun rejectsAnSValueAtOrAboveTheGroupOrder() {
        val v = verifier(checkNotNull(SignedDataVerifierImpl.TrustedKey.fromRaw("t1", hex(RFC_PUB_1))))
        val good = hex(RFC_SIG_1)
        // Add the group order L to S: the same point equation holds, but RFC 8032 requires S < L.
        val s = java.math.BigInteger(1, good.copyOfRange(32, 64).reversedArray())
        val malleable = s.add(GROUP_ORDER).toByteArray().reversedArray().copyOf(32)
        val forged = good.copyOfRange(0, 32) + malleable

        assertThat(v.verifyBytes(ByteArray(0), forged)).isInstanceOf(Verification.Invalid::class.java)
    }

    @Test
    fun rejectsKeysThatAreNotEd25519PublicKeys() {
        assertThat(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("k", "not base64!")).isNull()
        assertThat(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("k", "")).isNull()
        assertThat(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("k", "A".repeat(2000))).isNull()
        assertThat(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("", spki(newKeyPair()))).isNull()
        assertThat(SignedDataVerifierImpl.TrustedKey.fromRaw("k", ByteArray(31))).isNull()
        // y = p is not canonical.
        val nonCanonical = hex("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f")
        assertThat(SignedDataVerifierImpl.TrustedKey.fromRaw("k", nonCanonical)).isNull()
        // An RSA key in SubjectPublicKeyInfo form has another prefix and length.
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        assertThat(
            SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("k", Base64.getEncoder().encodeToString(rsa.public.encoded)),
        ).isNull()
    }

    @Test
    fun acceptsKeyTextWithWhiteSpace() {
        val text = spki(newKeyPair())
        val wrapped = " " + text.substring(0, 20) + "\n" + text.substring(20) + "\n"

        assertThat(SignedDataVerifierImpl.TrustedKey.fromSpkiBase64("k", wrapped)).isNotNull()
    }

    @Test
    fun fromResourcesTrustsTheReleaseKeyAndAddsAValidBuildKeyOnly() {
        assertThat(SignedDataVerifierImpl.fromResources().keyIds).containsExactly("release")

        val build = spki(newKeyPair())
        assertThat(SignedDataVerifierImpl.fromResources(build).keyIds).containsExactly("release", "build").inOrder()
        assertThat(SignedDataVerifierImpl.fromResources("garbage").keyIds).containsExactly("release")

        // The same key twice is kept once.
        val releaseText = checkNotNull(javaClass.getResource("/security/data-release.pub")).readText()
        assertThat(SignedDataVerifierImpl.fromResources(releaseText).keyIds).containsExactly("release")
    }

    private fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private companion object {
        val GROUP_ORDER: java.math.BigInteger =
            java.math.BigInteger.TWO.pow(252).add(java.math.BigInteger("27742317777372353535851937790883648493"))
        const val RFC_PUB_1 = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        const val RFC_SIG_1 = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065" +
            "224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        const val RFC_PUB_2 = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        const val RFC_SIG_2 = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223" +
            "ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
    }
}
