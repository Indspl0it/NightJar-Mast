package dev.nightjar.mast.core.api.security

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith

class IdHasherTest {

    private val salt = ByteArray(32) { (it + 1).toByte() }

    private fun fixedProvider(bytes: ByteArray = salt) = SaltProvider { bytes.copyOf() }

    @Test
    fun matchesTheFirstSixteenBytesOfHmacSha256() {
        // Reference values from a separate HMAC-SHA256 implementation with the salt 0x01..0x20.
        val hasher = IdHasher(fixedProvider())

        assertThat(hasher.hashHex("001010000000001")).isEqualTo("8439b81b42b1a459502042cd702548e0")
        assertThat(hasher.hashHex("35000000000089")).isEqualTo("e9bba6a6378767ec3279c73408431cb7")
        assertThat(hasher.hash("001010000000001")).hasLength(IdHasher.HASH_BYTES)
    }

    @Test
    fun theSameValueGivesTheSameTokenAndTheByteFormAgrees() {
        val hasher = IdHasher(fixedProvider())

        val a = hasher.hash("001010000000001")
        val b = hasher.hash("001010000000001")
        val c = hasher.hash("001010000000001".toByteArray(Charsets.UTF_8))

        assertThat(a).isEqualTo(b)
        assertThat(a).isEqualTo(c)
        assertThat(hasher.hash("001010000000002")).isNotEqualTo(a)
    }

    @Test
    fun anotherInstallSaltGivesAnotherToken() {
        val other = ByteArray(32) { (0xA0 + it).toByte() }

        val mine = IdHasher(fixedProvider()).hash("001010000000001")
        val theirs = IdHasher(fixedProvider(other)).hash("001010000000001")

        assertThat(mine).isNotEqualTo(theirs)
    }

    @Test
    fun rejectsAnEmptyValue() {
        val hasher = IdHasher(fixedProvider())

        assertFailsWith<IllegalArgumentException> { hasher.hash("") }
        assertFailsWith<IllegalArgumentException> { hasher.hash(ByteArray(0)) }
    }

    @Test
    fun rejectsASaltOfTheWrongLength() {
        assertFailsWith<IllegalStateException> { IdHasher(fixedProvider(ByteArray(31) { 1 })).hash("1") }
        assertFailsWith<IllegalStateException> { IdHasher(fixedProvider(ByteArray(33) { 1 })).hash("1") }
        assertFailsWith<IllegalStateException> { IdHasher(fixedProvider(ByteArray(0))).hash("1") }
    }

    @Test
    fun rejectsAnAllZeroSalt() {
        assertFailsWith<IllegalStateException> { IdHasher(fixedProvider(ByteArray(32))).hash("1") }
    }

    @Test
    fun aFailedSaltReadIsNotCachedAndTheNextCallTriesAgain() {
        val calls = AtomicInteger()
        val provider = SaltProvider {
            if (calls.incrementAndGet() == 1) throw java.io.IOException("keystore locked")
            salt.copyOf()
        }
        val hasher = IdHasher(provider)

        val error = assertFailsWith<IllegalStateException> { hasher.hash("001010000000001") }
        assertThat(error).hasCauseThat().isInstanceOf(java.io.IOException::class.java)
        assertThat(hasher.hashHex("001010000000001")).isEqualTo("8439b81b42b1a459502042cd702548e0")
        assertThat(calls.get()).isEqualTo(2)
    }

    @Test
    fun readsTheSaltOnceAndWipesTheReturnedCopy() {
        val calls = AtomicInteger()
        val handedOut = mutableListOf<ByteArray>()
        val provider = SaltProvider {
            calls.incrementAndGet()
            salt.copyOf().also { handedOut += it }
        }
        val hasher = IdHasher(provider)

        repeat(5) { hasher.hash("001010000000001") }

        assertThat(calls.get()).isEqualTo(1)
        assertThat(handedOut.single().all { it == 0.toByte() }).isTrue()
    }

    @Test
    fun isSafeToCallFromManyThreads() {
        val hasher = IdHasher(fixedProvider())
        fun imsi(n: Int) = "00101000000" + n.toString().padStart(4, '0')
        val expected = (0 until 50).associateWith { hasher.hashHex(imsi(it)) }
        val pool = Executors.newFixedThreadPool(8)
        try {
            val tasks = (0 until 400).map { n ->
                Callable { (n % 50) to hasher.hashHex(imsi(n % 50)) }
            }
            val results = pool.invokeAll(tasks).map { it.get(10, TimeUnit.SECONDS) }
            for ((key, hex) in results) assertThat(hex).isEqualTo(expected.getValue(key))
        } finally {
            pool.shutdownNow()
        }
    }
}
