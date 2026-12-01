package dev.nightjar.mast.core.api.fixtures

import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.toByteString
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Identifiers for fixtures and tests.
 *
 * A fixture never holds a real identifier. Every identifier in a fixture is an [IdHash] that
 * [hash] makes from a synthetic value with the fixed test salt [TEST_SALT]. Use the synthetic
 * values below as the input.
 */
public object TestIds {
    /** The fixed salt of every identifier hash in a fixture. */
    public const val TEST_SALT: String = "nightjar-test-salt"

    /** The byte length of an identifier hash. */
    public const val HASH_BYTES: Int = 16

    /** The test network, as MCC-MNC text. */
    public const val TEST_PLMN: String = "001-01"

    /** A synthetic subscriber identity on the test network. */
    public const val TEST_IMSI: String = "001010000000001"

    /**
     * The identifier hash of [value]: HMAC-SHA256 with the key [TEST_SALT] (UTF-8) over [value]
     * (UTF-8), cut to the first [HASH_BYTES] bytes. The same input always gives the same hash.
     */
    public fun hash(value: String): IdHash = IdHash(value_ = hashBytes(value).toByteString())

    /** The identifier hash of [value] as lower-case hex text (32 characters). */
    public fun hashHex(value: String): String = hashBytes(value).joinToString("") { "%02x".format(it) }

    private fun hashBytes(value: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(TEST_SALT.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(value.toByteArray(Charsets.UTF_8)).copyOf(HASH_BYTES)
    }
}
