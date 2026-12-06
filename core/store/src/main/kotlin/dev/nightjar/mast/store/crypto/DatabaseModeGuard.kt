package dev.nightjar.mast.store.crypto

import java.io.File
import java.io.IOException

/**
 * Keeps a database file of the other mode from opening, before the database object exists.
 *
 * A plain SQLite file starts with the 16 bytes `SQLite format 3` and a zero. An SQLCipher file looks
 * like random bytes. When the file is not of the mode that the build wants ([encrypted]), opening it
 * would fail ("file is not a database") or, worse, make the store report corruption. So the file moves
 * aside, with its `-wal`, `-shm` and `-journal` files, to `<name>.<mode>-aside-<ms>` ([Result.MOVED]).
 * The data stays on the phone, and a fresh database opens. Nothing is deleted.
 *
 * A missing or empty file, or a file of the wanted mode, is left alone ([Result.NONE]). A move that
 * fails gives [Result.FAILED] and never throws: the database then opens on the old file, as before.
 */
class DatabaseModeGuard(
    private val databaseFile: File,
    private val encrypted: Boolean,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** What [run] did. */
    enum class Result { NONE, MOVED, FAILED }

    fun run(): Result = try {
        if (!databaseFile.isFile) {
            Result.NONE
        } else {
            val plain = isPlainSqlite(databaseFile)
            when {
                plain == null -> Result.NONE
                // The file is plain while the build wants encryption, or not plain while it wants a plain file.
                plain == encrypted -> moveAside(plain)
                else -> Result.NONE
            }
        }
    } catch (e: IOException) {
        Result.FAILED
    } catch (e: SecurityException) {
        Result.FAILED
    }

    private fun moveAside(plain: Boolean): Result {
        val stamp = "${if (plain) "plain" else "encrypted"}-aside-${nowMs()}"
        for (suffix in SIDE_SUFFIXES) {
            val from = File(databaseFile.path + suffix)
            if (!from.exists()) continue
            val to = File(databaseFile.path + "." + stamp + suffix)
            if (!from.renameTo(to)) throw IOException("The file ${from.name} cannot be moved aside")
        }
        return Result.MOVED
    }

    companion object {
        private val SIDE_SUFFIXES = listOf("-wal", "-shm", "-journal", "")
        private val MAGIC = "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1)

        /** True for a plain SQLite file, false for any other content, null when the file is shorter than the header. */
        fun isPlainSqlite(file: File): Boolean? {
            val header = ByteArray(MAGIC.size)
            val read = file.inputStream().use { it.readNBytes(header, 0, header.size) }
            if (read < header.size) return null
            return header.contentEquals(MAGIC)
        }
    }
}
