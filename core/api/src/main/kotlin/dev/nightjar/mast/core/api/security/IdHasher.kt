package dev.nightjar.mast.core.api.security

import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Turns an identifier (IMSI, IMEI, MSISDN, ICCID, home PLMN) into a stable, non-reversible token.
 *
 * The token is the first [HASH_BYTES] bytes of HMAC-SHA256 over the UTF-8 bytes of the value,
 * keyed with the 32-byte per-install salt from [SaltProvider]. The same value gives the same token
 * on one install, and a different token on another install.
 *
 * The salt is read on the first hash, not in the constructor, so the object is cheap to inject.
 * If the provider throws, the hash call throws too and the next call tries again. A failed read is
 * never cached and never replaced with a default salt.
 *
 * The class is thread-safe.
 *
 * @since apiLevel 1
 */
public class IdHasher(private val saltProvider: SaltProvider) {

    private val lock = Any()

    // Guarded by lock. Null until the first successful salt read.
    private var mac: Mac? = null

    /**
     * Returns the 16-byte token for [value].
     *
     * The value is hashed exactly as given: the caller normalizes it first (for example removes
     * spaces from a phone number) so that one identifier always gives one token.
     *
     * @throws IllegalArgumentException if [value] is empty. An empty value is "unknown", and one
     *   shared token for every unknown identifier would look like one known identity.
     * @throws IllegalStateException if the salt provider fails or gives a salt of the wrong length.
     */
    public fun hash(value: String): ByteArray {
        require(value.isNotEmpty()) { "Cannot hash an empty identifier" }
        return hash(value.toByteArray(Charsets.UTF_8))
    }

    /**
     * Returns the 16-byte token for the raw bytes [value].
     *
     * @throws IllegalArgumentException if [value] is empty.
     * @throws IllegalStateException if the salt provider fails or gives a salt of the wrong length.
     */
    public fun hash(value: ByteArray): ByteArray {
        require(value.isNotEmpty()) { "Cannot hash an empty identifier" }
        val full = synchronized(lock) { macLocked().doFinal(value) }
        return full.copyOf(HASH_BYTES)
    }

    /** Returns the token for [value] as 32 lower-case hex characters. Same rules as [hash]. */
    public fun hashHex(value: String): String = toHex(hash(value))

    private fun macLocked(): Mac {
        mac?.let { return it }
        val salt = try {
            saltProvider.salt()
        } catch (e: Exception) {
            throw IllegalStateException("The identifier salt cannot be read", e)
        }
        try {
            check(salt.size == SaltProvider.SALT_BYTES) {
                "The identifier salt has ${salt.size} bytes, expected ${SaltProvider.SALT_BYTES}"
            }
            check(salt.any { it != 0.toByte() }) { "The identifier salt is all zero" }
            // SecretKeySpec keeps its own copy of the key bytes.
            val created = Mac.getInstance(ALGORITHM)
            created.init(SecretKeySpec(salt, ALGORITHM))
            mac = created
            return created
        } finally {
            Arrays.fill(salt, 0.toByte())
        }
    }

    public companion object {
        /** The token length in bytes. */
        public const val HASH_BYTES: Int = 16

        private const val ALGORITHM = "HmacSHA256"
        private val HEX = "0123456789abcdef".toCharArray()

        private fun toHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for ((i, b) in bytes.withIndex()) {
                val v = b.toInt() and 0xFF
                out[i * 2] = HEX[v ushr 4]
                out[i * 2 + 1] = HEX[v and 0x0F]
            }
            return String(out)
        }
    }
}
