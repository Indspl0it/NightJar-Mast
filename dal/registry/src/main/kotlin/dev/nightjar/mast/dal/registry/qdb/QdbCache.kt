package dev.nightjar.mast.dal.registry.qdb

import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * The qdb files that NightJar extracted from this phone, in app-private storage, keyed by sha256.
 * It also remembers which digest each modem build gave, so a restart on the same build needs no new
 * extraction.
 *
 * Layout in [dir]:
 * - `<sha256>.qdb`: one extracted database. The name is the digest of the content.
 * - `build-<sha256 of the build ID>.txt`: the database digest that the build gave.
 * - `*.partial`: a file that is being written. A crash leaves at most this file. [cleanPartial]
 *   removes it.
 *
 * Every file is checked again when it is read, because stored data can be damaged.
 *
 * @param dir The cache folder in app-private storage.
 * @param maxEntries The most databases kept. The oldest go first.
 */
class QdbCache(private val dir: File, private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    init {
        require(maxEntries >= 1) { "The cache must keep at least one database." }
    }

    /** A new partial file for an extraction, in the cache folder so that the final move is atomic. */
    fun newPartialFile(): File {
        ensureDir()
        return File.createTempFile("extract-", PARTIAL_SUFFIX, dir)
    }

    /**
     * Hashes [partial] and moves it into the cache under its digest. Returns the digest, or null
     * when the file is empty, larger than [maxBytes], or cannot be read or moved. [partial] is
     * gone after the call in every case.
     */
    fun commit(partial: File, maxBytes: Long): String? {
        try {
            val size = partial.length()
            if (!partial.isFile || size <= 0L || size > maxBytes) return null
            val sha = sha256(partial, maxBytes) ?: return null
            val target = fileFor(sha)
            if (target.isFile && sha256(target, maxBytes) == sha) return sha
            if (!partial.renameTo(target)) {
                target.delete()
                if (!partial.renameTo(target)) return null
            }
            trim(keep = sha)
            return sha
        } finally {
            if (partial.exists()) partial.delete()
        }
    }

    /** True when a database with [sha256] is cached and its content still has that digest. */
    fun contains(sha256: String, maxBytes: Long): Boolean {
        if (!SHA256.matches(sha256)) return false
        val file = fileFor(sha256)
        if (!file.isFile) return false
        if (sha256(file, maxBytes) == sha256) return true
        file.delete()
        return false
    }

    /** Remembers that [buildId] gave the database [sha256]. Returns false when it cannot be written. */
    fun rememberBuild(buildId: String, sha256: String): Boolean {
        if (!SHA256.matches(sha256)) return false
        return try {
            ensureDir()
            val target = buildFile(buildId)
            val partial = File(dir, target.name + PARTIAL_SUFFIX)
            partial.writeText(sha256)
            if (!partial.renameTo(target)) {
                target.delete()
                partial.renameTo(target)
            }
            target.isFile
        } catch (e: IOException) {
            false
        }
    }

    /** The database digest that [buildId] gave before, or null. */
    fun digestForBuild(buildId: String): String? = try {
        buildFile(buildId).takeIf { it.isFile && it.length() <= SHA256_TEXT_MAX }?.readText()?.trim()
            ?.takeIf { SHA256.matches(it) }
    } catch (e: IOException) {
        null
    }

    /** Removes partial files that a crash left behind. */
    fun cleanPartial() {
        dir.listFiles { f -> f.isFile && f.name.endsWith(PARTIAL_SUFFIX) }?.forEach { it.delete() }
    }

    private fun fileFor(sha: String): File = File(dir, "$sha$QDB_SUFFIX")

    private fun buildFile(buildId: String): File = File(dir, "build-${sha256Text(buildId)}.txt")

    private fun ensureDir() {
        if (!dir.isDirectory && !dir.mkdirs() &&
            !dir.isDirectory
        ) {
            throw IOException("Cannot create the qdb cache folder.")
        }
    }

    /** Keeps the newest [maxEntries] databases and always [keep]. */
    private fun trim(keep: String) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(QDB_SUFFIX) }?.toList().orEmpty()
        if (files.size <= maxEntries) return
        files.filter { it.name != "$keep$QDB_SUFFIX" }
            .sortedBy { it.lastModified() }
            .take(files.size - maxEntries)
            .forEach { it.delete() }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 4
        private const val QDB_SUFFIX = ".qdb"
        private const val PARTIAL_SUFFIX = ".partial"
        private const val SHA256_TEXT_MAX = 128L
        private val SHA256 = Regex("[0-9a-f]{64}")

        /** The sha256 of a file in lowercase hex, or null when it cannot be read or is larger than [maxBytes]. */
        fun sha256(file: File, maxBytes: Long): String? = try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > maxBytes) return null
                    digest.update(buffer, 0, n)
                }
            }
            hex(digest.digest())
        } catch (e: IOException) {
            null
        }

        private fun sha256Text(text: String): String =
            hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        private const val BUFFER_BYTES = 64 * 1024
    }
}
