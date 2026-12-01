package dev.nightjar.mast.store.export.bundle

import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The export folder `cacheDir/exports/`: names, temporary files and the 24 h cleanup.
 *
 * Only this folder is shared through the file provider, so every export file must live here.
 *
 * @param dir the export folder.
 * @param maxAgeMs how long a finished export stays.
 */
class ExportFiles(val dir: File, val maxAgeMs: Long = MAX_AGE_MS) {
    init {
        require(maxAgeMs > 0) { "The export age limit must be positive: $maxAgeMs" }
    }

    /**
     * A new, free file name `<prefix>-<yyyyMMdd-HHmm>.zip` for a bundle made at [nowMs] in [zone].
     * A second bundle in the same minute gets `-2`, then `-3` and so on. The folder is made when it
     * is missing.
     */
    @Throws(IOException::class)
    fun newFile(nowMs: Long, zone: ZoneId, prefix: String = EVIDENCE_PREFIX): File {
        require(PREFIX.matches(prefix)) { "Not a safe file name prefix: $prefix" }
        ensureDir()
        val stamp = STAMP.format(Instant.ofEpochMilli(nowMs).atZone(zone))
        val base = "$prefix-$stamp"
        for (n in 1..MAX_SAME_MINUTE) {
            val name = if (n == 1) "$base$ZIP" else "$base-$n$ZIP"
            val file = File(dir, name)
            if (!file.exists() && !partFor(file).exists()) return file
        }
        throw IOException("Too many exports in the same minute")
    }

    /** The temporary file that holds [target] while it is written. */
    fun partFor(target: File): File = File(target.parentFile, target.name + PART)

    /** True when [file] is a direct child of the export folder. Links are resolved first. */
    fun contains(file: File): Boolean = try {
        file.canonicalFile.parentFile == dir.canonicalFile
    } catch (_: IOException) {
        false
    }

    /**
     * Deletes every export older than the age limit at [nowMs], and every temporary file older than
     * one hour. A file dated more than the age limit in the future (the clock went back) is deleted
     * too, so no file stays for ever. Returns the number of files deleted.
     */
    fun deleteExpired(nowMs: Long): Int {
        var deleted = 0
        for (file in children()) {
            val modified = file.lastModified()
            val limit = if (file.name.endsWith(PART)) PART_MAX_AGE_MS else maxAgeMs
            val age = nowMs - modified
            val expired = modified == 0L || age >= limit || -age >= maxAgeMs
            if (expired && file.delete()) deleted++
        }
        return deleted
    }

    /** The time when the oldest remaining export expires, or null when the folder is empty. */
    fun nextExpiryMs(): Long? = children()
        .filter { !it.name.endsWith(PART) }
        .minOfOrNull { it.lastModified() }
        ?.let { if (it > Long.MAX_VALUE - maxAgeMs) Long.MAX_VALUE else it + maxAgeMs }

    /** Deletes every file in the export folder, for a wipe. Returns the number of files deleted. */
    fun deleteAll(): Int = children().count { it.delete() }

    private fun children(): List<File> =
        dir.listFiles()?.filter { it.isFile }?.take(MAX_LISTED) ?: emptyList()

    @Throws(IOException::class)
    private fun ensureDir() {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("The export folder cannot be made")
    }

    companion object {
        /** The folder name under the cache folder. The file provider paths name the same folder. */
        const val DIR_NAME: String = "exports"

        /** The name prefix of an evidence bundle. */
        const val EVIDENCE_PREFIX: String = "nightjar-evidence"

        /** 24 hours. */
        const val MAX_AGE_MS: Long = 24L * 60L * 60L * 1000L

        private const val PART_MAX_AGE_MS: Long = 60L * 60L * 1000L
        private const val ZIP = ".zip"
        private const val PART = ".part"
        private const val MAX_SAME_MINUTE = 99
        private const val MAX_LISTED = 10_000
        private val PREFIX = Regex("^[a-z][a-z0-9-]{0,63}$")
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.ROOT)
    }
}
