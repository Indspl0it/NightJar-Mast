package dev.nightjar.mast.detection.versioning

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import dev.nightjar.mast.detection.runtime.compile.DescriptorLoader
import java.io.IOException

/**
 * The installed descriptors read from an [AnalyzerAssetSource], and the files that were skipped.
 *
 * @property skipped files that could not be read, were too large or had no top-level `id` and
 *   `version`. The descriptor loader reports why in detail. Such a file is not archived.
 */
data class InstalledListing(val descriptors: List<InstalledDescriptor>, val skipped: List<String>)

/** Reads the installed descriptor files for the [DescriptorArchive]. */
object InstalledDescriptors {

    private val ID_LINE = Regex("""^id:\s*([a-z0-9_.-]{1,128})\s*$""", RegexOption.MULTILINE)
    private val VERSION_LINE = Regex("""^version:\s*(\d{1,9})\s*$""", RegexOption.MULTILINE)

    /**
     * Reads every `*.yaml` entry of [source], at most [DescriptorLoader.DEFAULT_MAX_FILES] files of
     * at most [DescriptorLoader.DEFAULT_MAX_FILE_BYTES] bytes each, the same limits as the loader.
     * A source that cannot be listed gives no descriptor and one skipped entry. Never throws on
     * bad data.
     */
    fun fromSource(source: AnalyzerAssetSource): InstalledListing {
        val listing = try {
            source.list()
        } catch (e: IOException) {
            return InstalledListing(emptyList(), listOf(AnalyzerAssetSource.ANALYZER_DIR))
        }
        val skipped = ArrayList<String>()
        val out = ArrayList<InstalledDescriptor>()
        val matching = listing.assets.filter { DescriptorLoader.matchesGlob(it.fileName) }.sortedBy { it.name }
        for (asset in matching.take(DescriptorLoader.DEFAULT_MAX_FILES)) {
            val text = try {
                asset.open().use { input ->
                    val bytes = input.readNBytes(DescriptorLoader.DEFAULT_MAX_FILE_BYTES + 1)
                    if (bytes.size > DescriptorLoader.DEFAULT_MAX_FILE_BYTES) null else String(bytes, Charsets.UTF_8)
                }
            } catch (e: IOException) {
                null
            }
            val parsed = text?.let { parse(it) }
            if (text == null || parsed == null) {
                skipped += asset.name
            } else {
                out += InstalledDescriptor(parsed.first, parsed.second, text)
            }
        }
        matching.drop(DescriptorLoader.DEFAULT_MAX_FILES).forEach { skipped += it.name }
        return InstalledListing(out, skipped)
    }

    /** The top-level `id` and `version` of a descriptor text, or null when either is missing or repeated. */
    internal fun parse(text: String): Pair<String, Int>? {
        val ids = ID_LINE.findAll(text).toList()
        val versions = VERSION_LINE.findAll(text).toList()
        if (ids.size != 1 || versions.size != 1) return null
        val version = versions.single().groupValues[1].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        return ids.single().groupValues[1] to version
    }
}

/**
 * The provenance of each finding of an incident, in the order of [findings]. A finding whose
 * descriptor the archive does not know gets a provenance with a null hash.
 */
fun DescriptorArchive.provenanceOf(findings: List<Finding>): List<Provenance> = findings.map { finding ->
    provenance(finding.analyzerId, finding.analyzerVersion)
        ?: Provenance(finding.analyzerId.ifBlank { UNKNOWN_ID }, finding.analyzerVersion.coerceAtLeast(1), null)
}

private const val UNKNOWN_ID = "unknown"
