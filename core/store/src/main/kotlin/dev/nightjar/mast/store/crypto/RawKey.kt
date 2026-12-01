package dev.nightjar.mast.store.crypto

private val HEX_DIGITS: ByteArray = "0123456789abcdef".encodeToByteArray()

/**
 * The SQLCipher raw-key literal `x'<64 hex digits>'` for a 32-byte key, as ASCII bytes.
 *
 * SQLCipher uses a key in this form as the encryption key itself and skips PBKDF2. The result is a
 * byte array, not a String, so the caller can zero it after use. The input is not changed.
 */
internal fun rawKeyLiteral(key: ByteArray): ByteArray {
    require(key.size == StoreKeys.SECRET_BYTES) { "The database key must be ${StoreKeys.SECRET_BYTES} bytes" }
    val out = ByteArray(3 + key.size * 2)
    out[0] = 'x'.code.toByte()
    out[1] = '\''.code.toByte()
    for (i in key.indices) {
        val value = key[i].toInt() and 0xff
        out[2 + 2 * i] = HEX_DIGITS[value ushr 4]
        out[3 + 2 * i] = HEX_DIGITS[value and 0x0f]
    }
    out[out.size - 1] = '\''.code.toByte()
    return out
}
