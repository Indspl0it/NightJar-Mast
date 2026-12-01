package dev.nightjar.mast.detection.analyzer_versioning.unit

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerAssetPaths
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorException
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.detection.analyzers.support.moduleFile

/**
 * The version lint of the analyzer descriptors, with the rules of `analyzer-versioning.yaml`:
 * required top-level fields, a whole-number version, a changelog entry for that version, and no
 * version lower than in the previous release manifest.
 */
internal object DescriptorVersionLint {
    /** The analyzer descriptors of this module: file name to text, sorted by file name. */
    fun shipped(): Map<String, String> =
        moduleFile("src/main/assets/analyzers").listFiles().orEmpty()
            .filter { it.isFile && it.name.endsWith(".yaml") }
            .sortedBy { it.name }
            .associate { it.name to it.readText() }

    /**
     * The problems of the descriptor [text] in the file [fileName]. Empty when the descriptor
     * passes.
     */
    fun problems(fileName: String, text: String, requireFields: List<String>, changelogEntryPerVersion: Boolean): List<String> {
        val out = ArrayList<String>()
        for (field in requireFields) {
            if (topLevel(text, field) == null) out += "$fileName: the field \"$field\" is missing"
        }
        val idText = topLevel(text, "id")
        if (idText != null && idText != AnalyzerAssetPaths.idForFileName(fileName)) {
            out += "$fileName: the id \"$idText\" does not match the file name"
        }
        val versionText = topLevel(text, "version")
        val version = versionText?.toIntOrNull()?.takeIf { it >= 1 }
        if (versionText != null && version == null) out += "$fileName: the version \"$versionText\" is not a whole number of 1 or more"

        val descriptor = try {
            AnalyzerDescriptorYaml.decode(text)
        } catch (e: AnalyzerDescriptorException) {
            out += "$fileName: the descriptor does not decode: ${e.message}"
            null
        }
        if (descriptor != null && changelogEntryPerVersion && descriptor.changelog.none { it.version == descriptor.version }) {
            out += "$fileName: the changelog has no entry for version ${descriptor.version}"
        }
        return out
    }

    /** The analyzer ID and version of each descriptor in [files] that has both, by ID. */
    fun versions(files: Map<String, String>): Map<String, Int> = files.values.mapNotNull { text ->
        val id = topLevel(text, "id") ?: return@mapNotNull null
        val version = topLevel(text, "version")?.toIntOrNull() ?: return@mapNotNull null
        id to version
    }.toMap()

    /**
     * Each analyzer whose version in [current] is lower than in [previous]. A new analyzer, or one
     * that the release removed, is not a lower version.
     */
    fun lowerVersions(current: Map<String, Int>, previous: Map<String, Int>): List<String> =
        current.entries.sortedBy { it.key }.mapNotNull { (id, version) ->
            val before = previous[id] ?: return@mapNotNull null
            if (version < before) "$id: version $version is lower than $before in the previous release" else null
        }

    /**
     * Reads a release manifest: one `<id> <version>` line per analyzer, `#` comment lines and
     * blank lines. A bad line or an ID twice fails the test.
     */
    fun readManifest(text: String): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        text.lines().forEachIndexed { index, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"))
            val version = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size != 2 || version == null || version < 1 || !ID.matches(parts[0])) {
                throw AssertionError("manifest line ${index + 1}: \"$raw\" is not \"<id> <version>\"")
            }
            if (out.put(parts[0], version) != null) throw AssertionError("manifest line ${index + 1}: ${parts[0]} comes twice")
        }
        return out
    }

    /**
     * The value of the top-level key [key], or null when the key is not there. A key whose value is
     * a block on the next lines gives [BLOCK], which is never a valid ID or version.
     */
    private fun topLevel(text: String, key: String): String? {
        val match = Regex("(?m)^${Regex.escape(key)}:[ ]*(.*?)[ ]*$").find(text) ?: return null
        val value = match.groupValues[1].substringBefore(" #").trim()
        return value.ifEmpty { BLOCK }
    }

    private const val BLOCK = "(block)"
    private val ID = Regex("^[a-z][a-z0-9_]*$")
}
