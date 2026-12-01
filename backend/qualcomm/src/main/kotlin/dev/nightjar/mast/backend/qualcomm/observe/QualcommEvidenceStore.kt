package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.dal.api.capability.CapabilityId
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The detailed capabilities that bridge events proved on this phone, and the modem build that
 * they were proved on.
 *
 * @property modemBuild The extended modem build identifier from the bridge, or an empty text when
 *   no build was reported yet.
 * @property capabilities The proved capabilities. Only IDs of [QualcommEvidence.EVENT_PROVEN].
 */
public data class EvidenceRecord(val modemBuild: String, val capabilities: Set<CapabilityId>) {
    public companion object {
        /** Nothing proved yet. */
        public val EMPTY: EvidenceRecord = EvidenceRecord("", emptySet())
    }
}

/**
 * Keeps the event evidence of the Qualcomm backend between app starts.
 *
 * A rare event (an identity request or a reject, for example) proves its capability only when it
 * comes. Without this store, each app start would wait for the next such event before the
 * detectors that need it could run, and would miss that event. The record is reset when the
 * bridge reports another modem build, because a new firmware can decode other messages.
 *
 * Both methods may throw; the provider then works with the evidence of this session only.
 */
public interface QualcommEvidenceStore {
    /** The stored record, or null when nothing is stored. */
    public fun load(): EvidenceRecord?

    /** Replaces the stored record. */
    public fun save(record: EvidenceRecord)

    public companion object {
        /** A store that keeps nothing. */
        public val NONE: QualcommEvidenceStore = object : QualcommEvidenceStore {
            override fun load(): EvidenceRecord? = null

            override fun save(record: EvidenceRecord) = Unit
        }
    }
}

/**
 * A [QualcommEvidenceStore] in one small text file in app storage: the first line is the modem
 * build, each other line one capability ID. It holds no identifier. A write goes to a temporary
 * file first and then replaces the file, so a crash never leaves half a record.
 */
public class FileQualcommEvidenceStore(private val file: File) : QualcommEvidenceStore {

    override fun load(): EvidenceRecord? {
        if (!file.isFile) return null
        if (file.length() > MAX_FILE_BYTES) return null
        val lines = file.readLines(Charsets.UTF_8)
        return decode(lines)
    }

    override fun save(record: EvidenceRecord) {
        val parent = file.parentFile ?: throw IOException("The evidence file has no folder")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("The evidence folder cannot be made")
        val temp = File(parent, file.name + TEMP_SUFFIX)
        temp.writeText(encode(record), Charsets.UTF_8)
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            temp.delete()
            throw IOException("The evidence file cannot be replaced", error)
        }
    }

    internal companion object {
        /** A record of every capability is far below this size. A larger file is not read. */
        const val MAX_FILE_BYTES: Long = 16L * 1024L

        /** The longest modem build text that is kept. */
        const val MAX_BUILD_CHARS: Int = 256

        private const val TEMP_SUFFIX = ".tmp"
        private const val BUILD_PREFIX = "build="

        fun encode(record: EvidenceRecord): String = buildString {
            append(BUILD_PREFIX).append(cleanBuild(record.modemBuild)).append('\n')
            record.capabilities
                .filter { it in QualcommEvidence.EVENT_PROVEN }
                .map { it.value }
                .sorted()
                .forEach { append(it).append('\n') }
        }

        /** Reads a record. Lines that are not a known capability are skipped, never trusted. */
        fun decode(lines: List<String>): EvidenceRecord? {
            val first = lines.firstOrNull() ?: return null
            if (!first.startsWith(BUILD_PREFIX)) return null
            val build = cleanBuild(first.removePrefix(BUILD_PREFIX))
            val known = QualcommEvidence.EVENT_PROVEN.associateBy { it.value }
            val capabilities = lines.drop(1).mapNotNullTo(LinkedHashSet()) { known[it.trim()] }
            return EvidenceRecord(build, capabilities)
        }

        /** A build text on one line, without control characters, at most [MAX_BUILD_CHARS]. */
        fun cleanBuild(build: String): String = build.filter { !it.isISOControl() }.trim().take(MAX_BUILD_CHARS)
    }
}
