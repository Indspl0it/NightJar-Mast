package dev.nightjar.mast.backend.aosp.sim

import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.decodeHex
import java.security.GeneralSecurityException

/**
 * Keyed hash of an ICCID with the per-install secret.
 *
 * The app binds this to the store identifier hasher (`IdentifierHasher.iccidHash`), so the hash in
 * a SIM event is the same value as the hash in the store SIM table. The result is HMAC-SHA256 in
 * hex, cut to [Iccid.HASH_HEX_LENGTH] characters. The hasher may throw while the secret is not
 * available. The collector then sends the event without a hash and never falls back to the raw
 * value.
 */
fun interface IccidHasher {
    fun iccidHash(iccid: String): String
}

/** ICCID checks and hashing. The raw value stays inside this package. */
internal object Iccid {
    /** Characters of the hex hash that the hasher returns: 16 bytes. */
    const val HASH_HEX_LENGTH: Int = 32

    private const val MIN_LENGTH = 18
    private const val MAX_LENGTH = 22

    /**
     * The ICCID with spaces and dashes removed and letters upper-cased, the same normalization as
     * the store hasher. Null when the value is absent, blank or not a plausible ICCID: the
     * framework returns an empty string without the privileged phone-state permission, and some
     * devices return all zeros or all `F` as a placeholder. Such values must not be hashed,
     * because every SIM would then share one hash.
     */
    fun normalize(raw: String?): String? {
        if (raw == null) return null
        val normalized = raw.filterNot { it == ' ' || it == '-' }.uppercase()
        if (normalized.length !in MIN_LENGTH..MAX_LENGTH) return null
        if (!normalized.all { it in '0'..'9' || it in 'A'..'F' }) return null
        if (normalized.all { it == '0' } || normalized.all { it == 'F' }) return null
        return normalized
    }

    /**
     * The keyed hash of [raw] as an [IdHash] of 16 bytes, or null when the ICCID is not usable or
     * the hasher fails or returns something that is not a 32-character hex hash.
     */
    fun hash(hasher: IccidHasher, raw: String?): IdHash? {
        val normalized = normalize(raw) ?: return null
        val hex = try {
            hasher.iccidHash(normalized)
        } catch (e: RuntimeException) {
            // Secret not available yet (or any other hasher failure): no hash, never the raw value.
            return null
        } catch (e: GeneralSecurityException) {
            return null
        }
        if (hex.length != HASH_HEX_LENGTH) return null
        val lower = hex.lowercase()
        if (!lower.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return IdHash(value_ = lower.decodeHex())
    }
}
