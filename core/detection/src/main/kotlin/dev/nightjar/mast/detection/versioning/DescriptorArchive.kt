package dev.nightjar.mast.detection.versioning

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** One descriptor that the app has installed now: its ID, its version and its file text. */
data class InstalledDescriptor(val analyzerId: String, val version: Int, val text: String)

/**
 * One archived descriptor file.
 *
 * @property firstSeenMs when the app first ran with this file.
 * @property retiredMs when an app update replaced or removed it, or null while it is installed.
 * @property textStored true when the file text is in the archive, so replay can use it.
 */
data class ArchiveEntry(
    val analyzerId: String,
    val version: Int,
    val sha256: String,
    val firstSeenMs: Long,
    val retiredMs: Long?,
    val textStored: Boolean,
)

/**
 * The result of [DescriptorArchive.recordInstalled].
 *
 * @property added files that the archive did not hold before.
 * @property retired files that are no longer installed.
 * @property tooLarge files whose text was larger than the limit: only their hash is kept.
 * @property dropped retired entries removed because the archive reached its entry limit.
 * @property saved false when the archive could not be written. The old state stays on disk.
 * @property indexSetAside true when this call moved an index that could not be read at load to
 *   [DescriptorArchive.badIndexFile] before it wrote the new index. Report it: the old index may
 *   name files that the new one does not.
 */
data class ArchiveUpdate(
    val added: Int,
    val retired: Int,
    val tooLarge: Int,
    val dropped: Int,
    val saved: Boolean,
    val indexSetAside: Boolean = false,
)

/**
 * Keeps every descriptor file the app ran with, so each finding can name the file it came from and
 * replay can run an older version.
 *
 * - [recordInstalled] runs at each start with the installed descriptors. A file that is no longer
 *   installed is marked retired with the time.
 * - [provenance] gives `analyzerId@version` and the SHA-256 for a finding.
 * - [descriptorText] gives the archived text for replay, checked against its hash.
 * - [prune] removes a retired file [RETENTION_MS] (90 days) after it was retired, or earlier when
 *   the raw events of the time it was installed are gone.
 *
 * Storage: one text file per SHA-256 and one index file, in [dir]. Each write goes to a temporary
 * file first and then replaces the old file, so a crash leaves the old or the new state, never a
 * half-written file. A broken index line is skipped and counted in [skippedLines]. No method
 * throws on bad data or an I/O error. The methods are synchronized.
 *
 * An index that could not be read in full at load ([loadFailed]) is never overwritten: the first
 * save moves it to [badIndexFile] (`index.tsv.bad`, or `index.tsv.bad.1` to `.9` when that name is
 * taken) and then writes the new index. When the move fails, nothing is saved. While [loadFailed]
 * is set, or while a set-aside index is in [dir], no text file is deleted, because the old index
 * may name files that the archive does not know.
 */
class DescriptorArchive(private val dir: File) {

    private val entries = ArrayList<ArchiveEntry>()

    /** Index lines that could not be read at load. Their files are not used. */
    var skippedLines: Int = 0
        private set

    /** True when the index at load could not be read, was too large, or had lines that were skipped. */
    var loadFailed: Boolean = false
        private set

    /** Where the index that could not be read was moved to, or null when it was not moved. */
    var badIndexFile: File? = null
        private set

    init {
        load()
    }

    /** Every entry, in the order of ID, version and first time seen. */
    @Synchronized
    fun entries(): List<ArchiveEntry> =
        entries.sortedWith(compareBy({ it.analyzerId }, { it.version }, { it.firstSeenMs }, { it.sha256 }))

    /** Records the descriptors installed now, at [nowMs]. */
    @Synchronized
    fun recordInstalled(current: List<InstalledDescriptor>, nowMs: Long): ArchiveUpdate {
        var added = 0
        var tooLarge = 0
        val currentKeys = HashSet<Triple<String, Int, String>>()
        for (descriptor in current) {
            if (!validId(descriptor.analyzerId) || descriptor.version < 1) continue
            val bytes = descriptor.text.toByteArray(Charsets.UTF_8)
            val sha = Fingerprint.sha256(bytes)
            val key = Triple(descriptor.analyzerId, descriptor.version, sha)
            if (!currentKeys.add(key)) continue
            val stored = if (bytes.size > MAX_TEXT_BYTES) {
                tooLarge++
                false
            } else {
                textFile(sha).isFile || writeAtomic(textFile(sha), bytes)
            }
            val index = entries.indexOfFirst { it.key == key }
            if (index < 0) {
                entries += ArchiveEntry(descriptor.analyzerId, descriptor.version, sha, nowMs, null, stored)
                added++
            } else {
                val old = entries[index]
                entries[index] = old.copy(retiredMs = null, textStored = old.textStored || stored)
            }
        }
        var retired = 0
        for (i in entries.indices) {
            val entry = entries[i]
            if (entry.retiredMs == null && entry.key !in currentKeys) {
                entries[i] = entry.copy(retiredMs = nowMs)
                retired++
            }
        }
        val dropped = enforceLimit()
        val movedBefore = badIndexFile
        val saved = save()
        val setAside = movedBefore == null && badIndexFile != null
        return ArchiveUpdate(added, retired, tooLarge, dropped, saved, indexSetAside = setAside)
    }

    /**
     * The provenance of [analyzerId] at [version]: the installed file, or else the most recently
     * retired one. The hash is null when the archive does not know that version.
     */
    @Synchronized
    fun provenance(analyzerId: String, version: Int): Provenance? {
        if (analyzerId.isBlank() || version < 1) return null
        val matching = entries.filter { it.analyzerId == analyzerId && it.version == version }
        val chosen = matching.firstOrNull { it.retiredMs == null }
            ?: matching.maxWithOrNull(compareBy({ it.retiredMs ?: Long.MAX_VALUE }, { it.firstSeenMs }))
        val shas = matching.map { it.sha256 }.toSet()
        return Provenance(analyzerId, version, chosen?.sha256, conflict = shas.size > 1)
    }

    /** The archived text of the file with [sha256], or null when it is missing or does not match. */
    @Synchronized
    fun descriptorText(analyzerId: String, version: Int, sha256: String): String? {
        val entry = entries.firstOrNull { it.key == Triple(analyzerId, version, sha256) } ?: return null
        if (!entry.textStored) return null
        val bytes = try {
            val file = textFile(sha256)
            if (!file.isFile || file.length() > MAX_TEXT_BYTES) return null
            file.readBytes()
        } catch (e: IOException) {
            return null
        }
        return if (Fingerprint.sha256(bytes) == sha256) String(bytes, Charsets.UTF_8) else null
    }

    /**
     * Removes the retired entries that are due at [nowMs]: retired [RETENTION_MS] ago or more, or
     * retired before [oldestRawEventMs], so no raw event of their time is left. A null
     * [oldestRawEventMs] means the oldest raw event is not known: only the age rule applies. A
     * retired time after [nowMs] (the clock went back) is never due by age. Returns the number of
     * removed entries.
     */
    @Synchronized
    fun prune(nowMs: Long, oldestRawEventMs: Long?): Int {
        val before = entries.size
        entries.removeAll { entry ->
            val retired = entry.retiredMs ?: return@removeAll false
            val oldByAge = nowMs >= retired && nowMs - retired >= RETENTION_MS
            val rawGone = oldestRawEventMs != null && oldestRawEventMs >= retired
            oldByAge || rawGone
        }
        val removed = before - entries.size
        if (removed > 0) {
            save()
            deleteUnusedTexts()
        }
        return removed
    }

    // ---- Storage -------------------------------------------------------------------------------

    private val ArchiveEntry.key: Triple<String, Int, String> get() = Triple(analyzerId, version, sha256)

    private fun textFile(sha256: String) = File(dir, "$sha256$TEXT_SUFFIX")

    private val indexFile get() = File(dir, INDEX_NAME)

    /** Drops the oldest retired entries above [MAX_ENTRIES]. Installed entries are never dropped. */
    private fun enforceLimit(): Int {
        val excess = entries.size - MAX_ENTRIES
        if (excess <= 0) return 0
        val victims = entries.filter { it.retiredMs != null }
            .sortedWith(compareBy({ it.retiredMs }, { it.firstSeenMs }))
            .take(excess)
            .map { it.key }
            .toSet()
        entries.removeAll { it.key in victims }
        deleteUnusedTexts()
        return victims.size
    }

    private fun deleteUnusedTexts() {
        // An index that could not be read may name texts that this archive does not know.
        if (loadFailed || hasSetAsideIndex()) return
        val used = entries.map { "${it.sha256}$TEXT_SUFFIX" }.toSet()
        val files = dir.listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (name.endsWith(TEXT_SUFFIX) && name !in used && Fingerprint.isSha256(name.removeSuffix(TEXT_SUFFIX))) {
                file.delete()
            }
        }
    }

    private fun load() {
        val file = indexFile
        if (!file.exists()) return
        if (!file.isFile) {
            // Something that is not a file has the index name. It is set aside like a bad index.
            skippedLines = 1
            loadFailed = true
            return
        }
        val lines = try {
            if (file.length() > MAX_INDEX_BYTES) {
                skippedLines = 1
                loadFailed = true
                return
            }
            file.readLines(Charsets.UTF_8)
        } catch (e: IOException) {
            skippedLines = 1
            loadFailed = true
            return
        } catch (e: SecurityException) {
            skippedLines = 1
            loadFailed = true
            return
        }
        for (line in lines) {
            if (line.isBlank() || line.startsWith("#")) continue
            val entry = parseLine(line)
            if (entry == null || entries.any { it.key == entry.key } || entries.size >= MAX_ENTRIES) {
                skippedLines++
            } else {
                entries += entry
            }
        }
        if (skippedLines > 0) loadFailed = true
    }

    /** True when a set-aside index from this or an earlier run is in [dir]. */
    private fun hasSetAsideIndex(): Boolean {
        val names = try {
            dir.list()
        } catch (e: SecurityException) {
            // The folder cannot be listed: assume a set-aside index, so nothing is deleted.
            return true
        } ?: return false
        return names.any { it == BAD_INDEX_NAME || it.startsWith("$BAD_INDEX_NAME.") }
    }

    /**
     * Moves the index that could not be read to a free `index.tsv.bad` name. Returns false when it
     * could not be moved: then the caller must not write the index.
     */
    private fun setAsideBadIndex(): Boolean {
        return try {
            val current = indexFile
            // Nothing left to move, for example after a manual removal. Texts stay protected,
            // because loadFailed stays set.
            if (!current.exists()) return true
            val target = (listOf(BAD_INDEX_NAME) + (1..MAX_BAD_INDEX_COPIES).map { "$BAD_INDEX_NAME.$it" })
                .map { File(dir, it) }
                .firstOrNull { !it.exists() }
                ?: return false
            if (!current.renameTo(target)) return false
            badIndexFile = target
            true
        } catch (e: SecurityException) {
            false
        }
    }

    private fun parseLine(line: String): ArchiveEntry? {
        val parts = line.split('\t')
        if (parts.size != FIELDS) return null
        val id = parts[0].takeIf(::validId) ?: return null
        val version = parts[1].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val sha = parts[2].takeIf(Fingerprint::isSha256) ?: return null
        val firstSeen = parts[3].toLongOrNull() ?: return null
        val retired = if (parts[4] == NONE) null else parts[4].toLongOrNull() ?: return null
        val stored = when (parts[5]) {
            "1" -> true
            "0" -> false
            else -> return null
        }
        return ArchiveEntry(id, version, sha, firstSeen, retired, stored)
    }

    private fun save(): Boolean {
        // Never write over an index that could not be read. Move it aside first.
        if (loadFailed && badIndexFile == null && !setAsideBadIndex()) return false
        val text = buildString {
            append(HEADER).append('\n')
            for (e in entries()) {
                append(e.analyzerId).append('\t').append(e.version).append('\t').append(e.sha256).append('\t')
                append(e.firstSeenMs).append('\t').append(e.retiredMs?.toString() ?: NONE).append('\t')
                append(if (e.textStored) "1" else "0").append('\n')
            }
        }
        return writeAtomic(indexFile, text.toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomic(target: File, bytes: ByteArray): Boolean {
        val tmp = File(dir, target.name + TMP_SUFFIX)
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            tmp.writeBytes(bytes)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (e: IOException) {
            tmp.delete()
            false
        } catch (e: SecurityException) {
            tmp.delete()
            false
        }
    }

    private fun validId(id: String): Boolean = ID.matches(id)

    companion object {
        /** How long a retired descriptor stays available for replay: 90 days. */
        const val RETENTION_MS: Long = 90L * 24 * 60 * 60 * 1000
        const val MAX_ENTRIES: Int = 1_024
        const val MAX_TEXT_BYTES: Int = 256 * 1024
        private const val MAX_INDEX_BYTES: Long = 1024L * 1024
        private const val FIELDS = 6
        private const val NONE = "-"
        private const val INDEX_NAME = "index.tsv"
        private const val BAD_INDEX_NAME = "index.tsv.bad"
        private const val MAX_BAD_INDEX_COPIES = 9
        private const val TEXT_SUFFIX = ".yaml"
        private const val TMP_SUFFIX = ".tmp"
        private const val HEADER = "# analyzer_id\tversion\tsha256\tfirst_seen_ms\tretired_ms\ttext_stored"
        private val ID = Regex("[a-z0-9_.-]{1,128}")
    }
}
