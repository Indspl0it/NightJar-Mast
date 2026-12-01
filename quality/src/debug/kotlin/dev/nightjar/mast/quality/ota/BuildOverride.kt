package dev.nightjar.mast.quality.ota

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Debug builds only. A fake build fingerprint and modem build ID for the update tests, so a test
 * can make the app see a system update without a real one.
 *
 * - The values live in a small file in the no-backup folder of the app, so they survive the app
 *   restart that the test needs. Nothing else reads or writes that file.
 * - [fingerprint] and [extBuildId] give the fake value when one is set, else the real value.
 * - A file that cannot be read or is not valid counts as "no override": the app then sees the real
 *   values, never a guessed one.
 *
 * The app binds it where it reads `Build.FINGERPRINT` and the modem build ID, in debug builds only.
 * It changes nothing on the phone or the modem.
 */
@Singleton
public class BuildOverride internal constructor(private val file: File) {

    @Inject
    public constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, FILE_NAME))

    /** The fake values. A null value means the real value applies. */
    public data class Values(val fingerprint: String?, val extBuildId: String?)

    private val lock = Any()

    /** The fake values, or null when none are set or the file is not valid. */
    public fun current(): Values? = synchronized(lock) { read() }

    /** The fake fingerprint when one is set, else [real]. */
    public fun fingerprint(real: String?): String? = current()?.fingerprint ?: real

    /** The fake modem build ID when one is set, else [real]. */
    public fun extBuildId(real: String?): String? = current()?.extBuildId ?: real

    /**
     * Sets the fake values. At least one must be set. Each value is 1 to [MAX_CHARS] printable
     * ASCII characters without white space. Returns the error text, or null when the values are
     * stored.
     */
    public fun set(fingerprint: String?, extBuildId: String?): String? {
        if (fingerprint == null && extBuildId == null) return "Set a fingerprint, a modem build ID or both."
        listOf(FINGERPRINT to fingerprint, EXT_BUILD_ID to extBuildId).forEach { (name, value) ->
            if (value != null && !valid(value)) return "$name must be 1 to $MAX_CHARS printable characters without spaces."
        }
        val text = buildString {
            fingerprint?.let { append(FINGERPRINT).append('=').append(it).append('\n') }
            extBuildId?.let { append(EXT_BUILD_ID).append('=').append(it).append('\n') }
        }
        return synchronized(lock) {
            try {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "$FILE_NAME.tmp")
                tmp.writeText(text, Charsets.US_ASCII)
                // An atomic move that replaces the old file. File.renameTo does not replace an
                // existing file on every file system.
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                null
            } catch (e: IOException) {
                "The override could not be stored: ${e.javaClass.simpleName}"
            }
        }
    }

    /** Removes the fake values. Returns true when no override is left. */
    public fun clear(): Boolean = synchronized(lock) { !file.exists() || file.delete() }

    private fun read(): Values? {
        val text = try {
            if (!file.isFile || file.length() > MAX_FILE_BYTES) return null
            file.readText(Charsets.US_ASCII)
        } catch (e: IOException) {
            return null
        }
        return parse(text)
    }

    internal companion object {
        const val FILE_NAME: String = "quality-build-override.txt"
        const val FINGERPRINT: String = "fingerprint"
        const val EXT_BUILD_ID: String = "ext_build_id"
        const val MAX_CHARS: Int = 256
        private const val MAX_FILE_BYTES = 1_024L
        private const val FIRST_PRINTABLE = '!'
        private const val LAST_PRINTABLE = '~'

        fun valid(value: String): Boolean =
            value.length in 1..MAX_CHARS && value.all { it in FIRST_PRINTABLE..LAST_PRINTABLE }

        /** The values of [text], or null when any line is not valid or no value is set. */
        fun parse(text: String): Values? {
            var fingerprint: String? = null
            var extBuildId: String? = null
            for (line in text.lines().filter { it.isNotEmpty() }) {
                val key = line.substringBefore('=', missingDelimiterValue = "")
                val value = line.substringAfter('=')
                if (!valid(value)) return null
                when (key) {
                    FINGERPRINT -> if (fingerprint == null) fingerprint = value else return null
                    EXT_BUILD_ID -> if (extBuildId == null) extBuildId = value else return null
                    else -> return null
                }
            }
            if (fingerprint == null && extBuildId == null) return null
            return Values(fingerprint, extBuildId)
        }
    }
}
