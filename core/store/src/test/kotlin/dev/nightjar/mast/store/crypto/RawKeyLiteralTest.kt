package dev.nightjar.mast.store.crypto

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RawKeyLiteralTest {

    @Test
    fun thirtyTwoByteKeyBecomesTheSqlCipherRawKeyLiteral() {
        val key = ByteArray(32) { it.toByte() }
        val literal = rawKeyLiteral(key)
        assertEquals(
            "x'000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f'",
            literal.decodeToString(),
        )
        // x, quote, 64 hex digits, quote: SQLCipher reads this as a raw key and skips PBKDF2.
        assertEquals(67, literal.size)
    }

    @Test
    fun highBytesUseTwoHexDigits() {
        val key = ByteArray(32) { 0xff.toByte() }
        assertEquals("x'" + "ff".repeat(32) + "'", rawKeyLiteral(key).decodeToString())
    }

    @Test
    fun theInputKeyIsNotChanged() {
        val key = ByteArray(32) { (it * 7).toByte() }
        val copy = key.copyOf()
        rawKeyLiteral(key)
        assertContentEquals(copy, key)
    }

    @Test
    fun aKeyOfAnotherSizeIsRejected() {
        assertFailsWith<IllegalArgumentException> { rawKeyLiteral(ByteArray(16)) }
    }
}
