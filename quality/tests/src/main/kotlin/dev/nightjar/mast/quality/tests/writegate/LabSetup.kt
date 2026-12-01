package dev.nightjar.mast.quality.tests.writegate

import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue

/**
 * The lab setup of the guarded-writer conformance tests, from instrumentation arguments.
 *
 * These tests talk to the real bridge. They run only on a lab device, never on a personal phone:
 * - The first gate is the lab-device rule of the test class: the lab marker file on the device
 *   must name the serial number of that device, and the argument `nightjar.labDevice` must be
 *   `true`. An operator makes the marker by hand on the lab device only.
 * - The argument [ARG_LAB_FINGERPRINT] must also equal `Build.FINGERPRINT` of the device. Every
 *   phone with the same build has the same fingerprint, so this is an extra check only. Type the
 *   fingerprint of the lab device from its records; never read it from the connected phone.
 *   When the argument is absent or different, every test is skipped.
 * - The lab runner starts the bridge with `NJ_APP_UID` set to the UID of this test package, so
 *   that the peer check accepts the test process.
 * - The lab profile allow-lists the scratch modem file [scratchEfsPath].
 *
 * Example:
 * ```
 * adb shell am instrument -w \
 *   -e nightjar.labDevice true \
 *   -e nightjarLabFingerprint <the recorded fingerprint of the lab device> \
 *   -e scratchEfsPath /nightjar_lab/scratch.bin \
 *   -e profileB64 <signed lab profile, base64> -e profileSigB64 <signature, base64> \
 *   -e certPinHex <SHA-256 of the signing certificate> \
 *   dev.nightjar.mast.quality.tests/androidx.test.runner.AndroidJUnitRunner
 * ```
 */
internal class LabSetup private constructor(
    val scratchEfsPath: String,
    val offListEfsPath: String,
    val profileBytes: ByteArray,
    val profileSig: ByteArray,
    val qdbSha256: ByteArray,
    val certPin: ByteArray,
    val researchActionId: String,
    val schemaMinor: Int,
) {
    companion object {
        const val ARG_LAB_FINGERPRINT: String = "nightjarLabFingerprint"
        const val ARG_SCRATCH_PATH: String = "scratchEfsPath"
        const val ARG_OFF_LIST_PATH: String = "offListEfsPath"
        const val ARG_PROFILE: String = "profileB64"
        const val ARG_PROFILE_SIG: String = "profileSigB64"
        const val ARG_QDB_SHA256: String = "qdbSha256Hex"
        const val ARG_CERT_PIN: String = "certPinHex"
        const val ARG_RESEARCH_ACTION: String = "researchActionId"
        const val ARG_SCHEMA_MINOR: String = "schemaMinor"

        /** The action ID of a research raw write when [ARG_RESEARCH_ACTION] is absent. */
        const val DEFAULT_RESEARCH_ACTION: String = "research_raw_write"

        private const val SHA256_BYTES = 32

        // Modem files and system paths that a scratch path must never be, also by mistake.
        private val FORBIDDEN_SCRATCH_PREFIXES = listOf("/nvm/num/", "/nv/item_files/rfnv", "/sys/", "/proc/", "/dev/")

        /**
         * Reads the lab setup. Skips the test when this is not the named lab device. Fails when the
         * device is the lab device but an argument is missing or malformed: a test with a wrong
         * setup proves nothing.
         */
        fun load(): LabSetup {
            val args = InstrumentationRegistry.getArguments()
            val fingerprint = args.getString(ARG_LAB_FINGERPRINT)?.trim().orEmpty()
            assumeTrue(
                "Lab-device test: set $ARG_LAB_FINGERPRINT to the fingerprint of the lab device.",
                fingerprint.isNotEmpty() && fingerprint == Build.FINGERPRINT,
            )
            return parse(args)
        }

        private fun parse(args: Bundle): LabSetup {
            val scratch = checkNotNull(efsPath(args, ARG_SCRATCH_PATH, required = true)) {
                "The lab argument $ARG_SCRATCH_PATH is missing."
            }
            val offList = efsPath(args, ARG_OFF_LIST_PATH, required = false)
                ?: (scratch.substringBeforeLast('/') + "/nightjar_not_allowed.bin")
            require(offList != scratch) { "$ARG_OFF_LIST_PATH must differ from $ARG_SCRATCH_PATH." }
            return LabSetup(
                scratchEfsPath = scratch,
                offListEfsPath = offList,
                profileBytes = base64(args, ARG_PROFILE),
                profileSig = base64(args, ARG_PROFILE_SIG),
                qdbSha256 = args.getString(ARG_QDB_SHA256)?.let { hex(it, ARG_QDB_SHA256, SHA256_BYTES) }
                    ?: ByteArray(0),
                certPin = hex(required(args, ARG_CERT_PIN), ARG_CERT_PIN, SHA256_BYTES),
                researchActionId = args.getString(ARG_RESEARCH_ACTION)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DEFAULT_RESEARCH_ACTION,
                schemaMinor = args.getString(ARG_SCHEMA_MINOR)?.let { raw ->
                    requireNotNull(raw.trim().toIntOrNull()?.takeIf { it >= 0 }) {
                        "$ARG_SCHEMA_MINOR must be a whole number of 0 or more."
                    }
                } ?: 0,
            )
        }

        private fun required(args: Bundle, name: String): String {
            val value = args.getString(name)?.trim().orEmpty()
            require(value.isNotEmpty()) { "The lab argument $name is missing." }
            return value
        }

        // A modem file path: absolute, no "." or ".." part, no empty part, not a forbidden prefix.
        private fun efsPath(args: Bundle, name: String, required: Boolean): String? {
            val raw = args.getString(name)?.trim().orEmpty()
            if (raw.isEmpty()) {
                require(!required) { "The lab argument $name is missing." }
                return null
            }
            require(raw.startsWith("/") && raw.length > 1) { "$name must be an absolute modem file path." }
            val parts = raw.removePrefix("/").split('/')
            require(parts.none { it.isEmpty() || it == "." || it == ".." }) { "$name has an empty, . or .. part." }
            require(FORBIDDEN_SCRATCH_PREFIXES.none { raw.startsWith(it) }) {
                "$name points at an identity, calibration or system path. Use a scratch file."
            }
            return raw
        }

        private fun base64(args: Bundle, name: String): ByteArray {
            val bytes = try {
                Base64.decode(required(args, name), Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("$name is not valid base64.", e)
            }
            require(bytes.isNotEmpty()) { "$name is empty." }
            return bytes
        }

        private fun hex(text: String, name: String, length: Int): ByteArray {
            val clean = text.trim().lowercase()
            require(clean.length == length * 2 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
                "$name must be $length bytes in hex."
            }
            return ByteArray(length) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
    }
}
