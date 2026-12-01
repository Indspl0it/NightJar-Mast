package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.api.IdentifierHasher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * [IdentifierHasher] with HMAC-SHA256 and the per-install secret from [secretSource].
 *
 * The secret is read once and kept only inside a [SecretKeySpec]. The raw identifier is used only
 * for the hash and is never stored or logged.
 *
 * Failure behaviour:
 * - A blank ICCID or BSSID throws [IllegalArgumentException]: all blank values would share one
 *   hash and merge unrelated rows. An empty SSID is valid (hidden networks) and is hashed.
 * - Secret unavailable: [StoreKeyException]. The next call tries the secret again.
 * - Secret lost while store data exists: [StoreKeyException] from the secret source. The secret is
 *   never replaced then, so new hashes always match stored rows.
 */
class HmacIdentifierHasher(private val secretSource: SecretSource) : IdentifierHasher {

    private val key: SecretKeySpec by lazy {
        val bytes = secretSource.read()
        try {
            SecretKeySpec(bytes, HMAC)
        } finally {
            bytes.fill(0)
        }
    }

    override fun iccidHash(iccid: String): String {
        val normalized = IdentifierHasher.normalizeIccid(iccid)
        require(normalized.isNotBlank()) { "The ICCID is blank" }
        return hash(normalized)
    }

    override fun bssidHash(bssid: String): String {
        require(bssid.isNotBlank()) { "The BSSID is blank" }
        return hash(bssid.lowercase())
    }

    override fun ssidHash(ssid: String): String = hash(ssid)

    private fun hash(input: String): String {
        val mac = Mac.getInstance(HMAC)
        mac.init(key)
        val digest = mac.doFinal(input.encodeToByteArray())
        val hex = StringBuilder(IdentifierHasher.HASH_LENGTH)
        for (byte in digest) {
            if (hex.length >= IdentifierHasher.HASH_LENGTH) break
            val value = byte.toInt() and 0xff
            hex.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return hex.substring(0, IdentifierHasher.HASH_LENGTH)
    }

    private companion object {
        const val HMAC = "HmacSHA256"
        const val HEX = "0123456789abcdef"
    }
}
