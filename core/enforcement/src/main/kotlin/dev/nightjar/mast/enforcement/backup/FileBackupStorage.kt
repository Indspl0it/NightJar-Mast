package dev.nightjar.mast.enforcement.backup

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * [BackupStorage] on the file system. The app gives the app-private folder (for example
 * `filesDir/backup`) and its dispatcher for blocking file work.
 *
 * Every call refuses a file that is not inside [root] after the path is made canonical, so a
 * copier that names another place cannot make this module read or remove it.
 */
class FileBackupStorage(
    override val root: File,
    private val io: CoroutineDispatcher,
) : BackupStorage {

    override suspend fun freeBytes(): Long? = withContext(io) {
        try {
            root.mkdirs()
            root.usableSpace.takeIf { it > 0 }
        } catch (_: SecurityException) {
            null
        }
    }

    override suspend fun makeDir(dir: File): Boolean = withContext(io) {
        inside(dir) && try {
            dir.isDirectory || dir.mkdirs()
        } catch (_: SecurityException) {
            false
        }
    }

    override suspend fun sha256(file: File): String? = withContext(io) {
        if (!inside(file) || !file.isFile) return@withContext null
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered(BUFFER_BYTES).use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    override suspend fun sizeOf(file: File): Long? = withContext(io) {
        if (inside(file) && file.isFile) file.length() else null
    }

    override suspend fun discard(dir: File) {
        withContext(io) {
            // Only a backup folder strictly inside the root, never the root itself.
            if (!inside(dir) || canonical(dir) == canonical(root)) return@withContext
            try {
                dir.deleteRecursively()
            } catch (_: SecurityException) {
                // The folder stays. It has no manifest, so no check ever uses it.
            }
        }
    }

    /** True when [file] is [root] or inside it, after both paths are made canonical. */
    fun inside(file: File): Boolean {
        val r = canonical(root) ?: return false
        val f = canonical(file) ?: return false
        return f == r || f.startsWith(r + File.separator)
    }

    private fun canonical(file: File): String? =
        try {
            file.canonicalPath
        } catch (_: IOException) {
            null
        }

    private companion object {
        const val BUFFER_BYTES = 256 * 1024
    }
}
