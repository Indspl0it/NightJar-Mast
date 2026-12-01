package dev.nightjar.mast.app.wiring.bringup

import java.util.Base64

/**
 * The data signing public key of the installed app, in the form the bridge reads: the raw 32-byte
 * Ed25519 key as 64 lowercase hex digits. The app's data files are signed with this key; a debug
 * build makes its own key once per checkout, so the bridge cannot know it from its build.
 */
internal object AppDataKey {
    /** The DER prefix of an Ed25519 SubjectPublicKeyInfo; the raw key follows it. */
    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
    )
    private const val KEY_BYTES = 32
    private const val MAX_TEXT_CHARS = 1024

    /** The raw key of [spkiBase64] (the bundled public key file text), or null when it is not one. */
    fun hexOf(spkiBase64: String): String? {
        if (spkiBase64.length > MAX_TEXT_CHARS) return null
        val der = try {
            Base64.getDecoder().decode(spkiBase64.filterNot { it.isWhitespace() })
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (der.size != SPKI_PREFIX.size + KEY_BYTES) return null
        if (!der.copyOfRange(0, SPKI_PREFIX.size).contentEquals(SPKI_PREFIX)) return null
        return der.copyOfRange(SPKI_PREFIX.size, der.size).joinToString("") { "%02x".format(it) }
    }
}
