package dev.nightjar.mast.dal.registry.probe.tier

import java.security.MessageDigest

/**
 * The values that decide when the probe runs again. The build fingerprint and the extended modem
 * build identifier are kept only as SHA-256 digests, so the stored record never holds them.
 *
 * @property fingerprintSha256 The digest of `Build.FINGERPRINT`, or null when it was not read.
 * @property extBuildIdSha256 The digest of the extended modem build identifier, or null when it
 *   was not read.
 * @property apiLevel The app API level.
 */
data class ProbeTriggerState(val fingerprintSha256: String?, val extBuildIdSha256: String?, val apiLevel: Int) {
    init {
        require(fingerprintSha256 == null || isDigest(fingerprintSha256)) { "fingerprintSha256 is not a digest" }
        require(extBuildIdSha256 == null || isDigest(extBuildIdSha256)) { "extBuildIdSha256 is not a digest" }
        require(apiLevel >= 0) { "apiLevel must not be negative: $apiLevel" }
    }

    companion object {
        private const val DIGEST_CHARS: Int = 64

        /**
         * The state for the raw values. A null or blank value is kept as null, which means "not
         * read". The values are trimmed before the digest.
         */
        fun of(fingerprint: String?, extBuildId: String?, apiLevel: Int): ProbeTriggerState =
            ProbeTriggerState(digestOrNull(fingerprint), digestOrNull(extBuildId), apiLevel)

        internal fun isDigest(text: String): Boolean =
            text.length == DIGEST_CHARS && text.all { it in '0'..'9' || it in 'a'..'f' }

        private fun digestOrNull(value: String?): String? {
            val trimmed = value?.trim()
            if (trimmed.isNullOrEmpty()) return null
            val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
            val out = StringBuilder(DIGEST_CHARS)
            for (b in digest) {
                val v = b.toInt() and BYTE_MASK
                out.append(HEX[v ushr NIBBLE_BITS]).append(HEX[v and NIBBLE_MASK])
            }
            return out.toString()
        }

        private const val HEX: String = "0123456789abcdef"
        private const val BYTE_MASK: Int = 0xFF
        private const val NIBBLE_BITS: Int = 4
        private const val NIBBLE_MASK: Int = 0x0F
    }
}

/** Why the probe runs. [key] is the stable name in the stored record. */
enum class ReprobeReason(val key: String) {
    /** No previous report exists, or it cannot be read. */
    FIRST_RUN("first_run"),

    /** `Build.FINGERPRINT` changed, or it can no longer be read: an OS update. */
    FINGERPRINT_CHANGED("fingerprint_changed"),

    /** The extended modem build identifier changed, or it can no longer be read: a modem update. */
    EXT_BUILD_ID_CHANGED("ext_build_id_changed"),

    /** The app API level changed: an app update. */
    API_LEVEL_CHANGED("api_level_changed"),

    /** The user asked for a probe from Health or Research. */
    USER_REQUEST("user_request"),

    /** The background check of the log mode found a known mode. */
    OTA_LOG_MODE_RECHECK("ota_log_mode_recheck"),
    ;

    companion object {
        /** The reason for [key], or null for an unknown key. */
        fun fromKey(key: String): ReprobeReason? = entries.firstOrNull { it.key == key }
    }
}

/** Decides whether the probe runs again. */
object ReprobeTriggers {
    /**
     * The reasons to probe now, in enum order. An empty list means no probe is needed.
     *
     * A value that was read before and cannot be read now counts as changed, because the probe
     * cannot confirm that it stayed the same. A value that was not read before and is not read now
     * does not count, so an unreadable value does not start a probe on every app start. A value
     * that is read for the first time counts as changed once.
     */
    fun reasons(previous: ProbeTriggerState?, current: ProbeTriggerState, userRequest: Boolean): List<ReprobeReason> {
        val found = mutableSetOf<ReprobeReason>()
        if (previous == null) {
            found += ReprobeReason.FIRST_RUN
        } else {
            if (changed(previous.fingerprintSha256, current.fingerprintSha256)) {
                found += ReprobeReason.FINGERPRINT_CHANGED
            }
            if (changed(previous.extBuildIdSha256, current.extBuildIdSha256)) {
                found += ReprobeReason.EXT_BUILD_ID_CHANGED
            }
            if (previous.apiLevel != current.apiLevel) found += ReprobeReason.API_LEVEL_CHANGED
        }
        if (userRequest) found += ReprobeReason.USER_REQUEST
        return ReprobeReason.entries.filter { it in found }
    }

    private fun changed(before: String?, now: String?): Boolean = when {
        now == null -> before != null
        else -> now != before
    }
}
