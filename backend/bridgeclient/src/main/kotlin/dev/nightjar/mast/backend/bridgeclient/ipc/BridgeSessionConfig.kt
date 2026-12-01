package dev.nightjar.mast.backend.bridgeclient.ipc

import dev.nightjar.mast.contract.ipc.IpcConstants
import nightjar.contract.v1.MaskSet
import nightjar.contract.v1.QdbDigest

/**
 * What the client sends in `Hello`, `Configure` and `Subscribe` on each connection.
 *
 * The bridge verifies the Ed25519 signature of [profileBytes] itself and never reads app
 * storage. The client sends the bytes as they are.
 *
 * @property appVersion App version name for `Hello`.
 * @property identifierSalt Exactly 32 bytes. Secret: it keys every identifier hash. It never goes
 *   to a log, and [toString] does not show it.
 * @property profileBytes The signed device profile.
 * @property profileSig Ed25519 signature of [profileBytes].
 * @property qdbSha256 SHA-256 of the main message database that the profile expects.
 * @property qdbs One digest for each message database that the profile expects.
 * @property appUid Linux UID of the app. The bridge compares it with the peer UID.
 * @property certPin SHA-256 of the app signing certificate (32 bytes).
 * @property maskSet Log mask set of the current mode: minimal, standard or research.
 * @property customMask Log codes for [MaskSet.MASK_SET_CUSTOM]. Empty for the other sets.
 */
class BridgeSessionConfig(
    val appVersion: String,
    val identifierSalt: ByteArray,
    val profileBytes: ByteArray,
    val profileSig: ByteArray,
    val qdbSha256: ByteArray,
    val qdbs: List<QdbDigest>,
    val appUid: Int,
    val certPin: ByteArray,
    val maskSet: MaskSet,
    val customMask: ByteArray = ByteArray(0),
) {
    /**
     * Checks the values that the bridge refuses before it reads them.
     *
     * @return null when the values are usable, else a short machine-readable code.
     */
    fun problem(): String? = when {
        identifierSalt.size != IpcConstants.IDENTIFIER_SALT_BYTES -> "config_salt_length"
        profileBytes.isEmpty() -> "config_profile_empty"
        profileSig.isEmpty() -> "config_profile_unsigned"
        appUid < 0 -> "config_app_uid_invalid"
        certPin.size != CERT_PIN_BYTES -> "config_cert_pin_length"
        maskSet == MaskSet.MASK_SET_UNSPECIFIED -> "config_mask_set_unknown"
        maskSet == MaskSet.MASK_SET_CUSTOM && customMask.isEmpty() -> "config_custom_mask_empty"
        maskSet != MaskSet.MASK_SET_CUSTOM && customMask.isNotEmpty() -> "config_custom_mask_unexpected"
        else -> null
    }

    /** Shows sizes only. The salt, the pin and the profile never go to a log. */
    override fun toString(): String =
        "BridgeSessionConfig(appVersion=$appVersion, profile=${profileBytes.size} bytes, " +
            "qdbs=${qdbs.size}, maskSet=$maskSet, customMask=${customMask.size} bytes)"

    private companion object {
        const val CERT_PIN_BYTES = 32
    }
}

/** Gives the client the session values before each connection. */
fun interface BridgeSessionConfigSource {
    /**
     * Returns the current values, or null when they are not ready, for example before the
     * device profile is loaded. The client then does not connect and tries again later.
     */
    suspend fun current(): BridgeSessionConfig?
}
