package dev.nightjar.mast.recorder.runtime

import java.io.File
import java.io.IOException

/** Gives the ID of the current boot of the phone, or null when it cannot be read. */
fun interface BootIdSource {
    fun read(): String?
}

/**
 * Reads the boot ID that the kernel makes at each boot. The ID is random, it changes at each
 * boot, and it does not identify the phone or the user.
 *
 * @param file the kernel file. Tests give another file.
 */
class FileBootIdSource(private val file: File = File(BOOT_ID_PATH)) : BootIdSource {
    override fun read(): String? {
        val bytes = try {
            file.inputStream().use { it.readNBytes(MAX_BYTES + 1) }
        } catch (e: IOException) {
            return null
        } catch (e: SecurityException) {
            return null
        }
        if (bytes.size > MAX_BYTES) return null
        return parse(String(bytes, Charsets.US_ASCII))
    }

    companion object {
        /** The kernel file with the boot ID. */
        const val BOOT_ID_PATH: String = "/proc/sys/kernel/random/boot_id"

        private const val MAX_BYTES = 64
        private val PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

        /** The boot ID in [text], or null when [text] is not one boot ID in UUID form. */
        fun parse(text: String): String? = text.trim().lowercase().takeIf { PATTERN.matches(it) }
    }
}
