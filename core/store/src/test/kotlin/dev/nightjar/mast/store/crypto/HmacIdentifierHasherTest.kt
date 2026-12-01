package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.api.IdentifierHasher
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class HmacIdentifierHasherTest {

    // Synthetic test identifiers only. Expected values: HMAC-SHA256 with the secret 00 01 .. 1f,
    // lower-case hex, first 32 characters.
    private val secret = ByteArray(32) { it.toByte() }
    private val hasher = HmacIdentifierHasher { secret.copyOf() }

    @Test
    fun iccidHashIsHmacSha256HexCutTo32Characters() {
        assertEquals("05a2725ac6651095b3902dd0d97939ab", hasher.iccidHash("8900101000000000017"))
    }

    @Test
    fun iccidIsNormalizedBeforeHashing() {
        val plain = hasher.iccidHash("8900101000000000017")
        assertEquals(plain, hasher.iccidHash("8900 1010-0000 0000 017"))
    }

    @Test
    fun bssidIsLowerCasedBeforeHashing() {
        assertEquals("1e4993b0ed7fa2d5f87db602e8865217", hasher.bssidHash("AA:BB:CC:00:11:22"))
    }

    @Test
    fun ssidIsHashedAsIs() {
        assertEquals("227465fa5c1e7bcf91e35c52504d5307", hasher.ssidHash("NightJar Test"))
        assertNotEquals(hasher.ssidHash("NightJar Test"), hasher.ssidHash("nightjar test"))
    }

    @Test
    fun hashIsLowerCaseHexOfTheFixedLength() {
        val hash = hasher.iccidHash("8900101000000000017")
        assertEquals(IdentifierHasher.HASH_LENGTH, hash.length)
        assertTrue(hash.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(hash.contains("8900101000000000017"))
    }

    @Test
    fun anotherInstallSecretGivesAnotherHash() {
        val other = HmacIdentifierHasher { ByteArray(32) { (it + 1).toByte() } }
        assertNotEquals(hasher.iccidHash("8900101000000000017"), other.iccidHash("8900101000000000017"))
    }

    @Test
    fun theSecretIsReadOnceAndTheReturnedArrayIsZeroed() {
        var reads = 0
        val handedOut = mutableListOf<ByteArray>()
        val counting = HmacIdentifierHasher {
            reads++
            secret.copyOf().also { handedOut += it }
        }
        counting.iccidHash("8900101000000000017")
        counting.ssidHash("NightJar Test")
        assertEquals(1, reads)
        assertTrue(handedOut.single().all { it == 0.toByte() })
    }

    @Test
    fun blankIccidIsRejected() {
        for (value in listOf("", " ", " - -")) {
            assertFailsWith<IllegalArgumentException> { hasher.iccidHash(value) }
        }
    }

    @Test
    fun blankBssidIsRejected() {
        assertFailsWith<IllegalArgumentException> { hasher.bssidHash("") }
        assertFailsWith<IllegalArgumentException> { hasher.bssidHash("  ") }
    }

    @Test
    fun emptySsidOfAHiddenNetworkIsHashed() {
        assertEquals(IdentifierHasher.HASH_LENGTH, hasher.ssidHash("").length)
        assertNotEquals(hasher.ssidHash(""), hasher.ssidHash(" "))
    }

    @Test
    fun nonAsciiSsidIsHashedAsUtf8() {
        assertEquals("64366d1bc55046d9684d502ff7301e6c", hasher.ssidHash("Café नेट"))
    }

    @Test
    fun anUnavailableSecretFailsAndALaterCallRetries() {
        var attempts = 0
        val flaky = HmacIdentifierHasher {
            attempts++
            if (attempts == 1) {
                throw StoreKeyException(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "Keystore busy")
            }
            secret.copyOf()
        }
        val error = assertFailsWith<StoreKeyException> { flaky.iccidHash("8900101000000000017") }
        assertEquals(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, error.reason)
        assertEquals("05a2725ac6651095b3902dd0d97939ab", flaky.iccidHash("8900101000000000017"))
        assertEquals(2, attempts)
    }
}
