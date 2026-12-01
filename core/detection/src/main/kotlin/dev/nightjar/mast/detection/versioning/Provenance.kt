package dev.nightjar.mast.detection.versioning

import java.security.MessageDigest

/**
 * The analyzer behind a finding: its ID, its version and the SHA-256 of the descriptor file it ran
 * with.
 *
 * @property sha256 64 lower-case hexadecimal characters, or null when the archive does not know the
 *   descriptor. A null hash is shown as "not known", never as a match.
 * @property conflict True when the archive holds more than one file for this ID and version: the
 *   file changed without a new version. [sha256] is then the most recently installed file.
 */
data class Provenance(
    val analyzerId: String,
    val version: Int,
    val sha256: String?,
    val conflict: Boolean = false,
) {
    init {
        require(analyzerId.isNotBlank()) { "A provenance needs an analyzer ID." }
        require(version >= 1) { "An analyzer version starts at 1: $version" }
        require(sha256 == null || Fingerprint.isSha256(sha256)) { "Not a lower-case SHA-256: $sha256" }
    }

    /** `analyzerId@version`, for example `null_cipher@3`. */
    val label: String get() = "$analyzerId@$version"
}

/** SHA-256 fingerprints of descriptor files. */
object Fingerprint {
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** The SHA-256 of [bytes] as 64 lower-case hexadecimal characters. */
    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /** The SHA-256 of [text] in UTF-8. */
    fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

    fun isSha256(text: String): Boolean = SHA256.matches(text)

    private const val HEX = "0123456789abcdef"
}
