package dev.nightjar.mast.quality.static.structure

import dev.nightjar.mast.quality.catalog.CatalogConformance

/**
 * Every descriptor, analyzer (`src/main/assets/analyzers/<id>.yaml`) or feature
 * (`src/main/assets/features/<id>.yaml`), must name only capabilities from the catalog, and every
 * `@string/<key>` it names must resolve in the owning module: a `<string>`, `<plurals>` or
 * `<string-array>` with that name in `<module>/src/main/res/values/` (the default language).
 *
 * The capability rules are the catalog conformance rules: an alias, a withdrawn ID or an unknown
 * ID fails, and so does a descriptor that cannot be read. YAML comments are not scanned for
 * string keys.
 */
internal object DescriptorReferenceGate {
    private val DESCRIPTOR = Regex("""^(.+)/src/main/assets/(analyzers|features)/[^/]+\.yaml$""")
    private val VALUES_FILE = Regex("""^(.+)/src/main/res/values/[^/]+\.xml$""")
    private val STRING_REF = Regex("""@string/([A-Za-z0-9_.]+)""")
    private val RESOURCE_NAME = Regex("""<(string|plurals|string-array)\b[^>]*?\bname\s*=\s*"([^"]+)"""")
    private val XML_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)

    fun descriptorPaths(tree: SourceTree): List<String> = tree.paths.filter { DESCRIPTOR.matches(it) }

    fun check(tree: SourceTree, catalog: CatalogConformance): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        val keysByModule = stringKeysByModule(tree)
        for (path in descriptorPaths(tree)) {
            val module = DESCRIPTOR.matchEntire(path)?.groupValues?.get(1) ?: continue
            val text = tree.read(path)
            if (text == null) {
                findings += StructureFinding(path, "cannot be read")
                continue
            }
            for (violation in catalog.checkDescriptor(path, text)) {
                findings += StructureFinding(path, violation.toString().removePrefix("$path:").trimStart())
            }
            val keys = keysByModule[module].orEmpty()
            for ((line, key) in stringRefs(text)) {
                if (key !in keys) {
                    findings += StructureFinding(
                        "$path:$line",
                        "@string/$key does not resolve. Add <string name=\"$key\"> to " +
                            "$module/src/main/res/values/strings_<detector>.xml",
                    )
                }
            }
        }
        return findings
    }

    /** The `@string/` keys in [text] with their 1-based line, outside YAML comments. */
    fun stringRefs(text: String): List<Pair<Int, String>> =
        text.lineSequence().withIndex().flatMap { (index, line) ->
            STRING_REF.findAll(withoutYamlComment(line)).map { index + 1 to it.groupValues[1] }
        }.toList()

    /** The line without a YAML comment: a `#` at the line start or after a space, outside quotes. */
    fun withoutYamlComment(line: String): String {
        var quote: Char? = null
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                quote == '"' && ch == '\\' -> i++
                quote == '\'' && ch == '\'' && line.getOrNull(i + 1) == '\'' -> i++
                quote != null && ch == quote -> quote = null
                quote == null && (ch == '"' || ch == '\'') -> quote = ch
                quote == null && ch == '#' && (i == 0 || line[i - 1].isWhitespace()) -> return line.substring(0, i)
            }
            i++
        }
        return line
    }

    /** Resource names declared in the default `values/` folder of each module. */
    fun stringKeysByModule(tree: SourceTree): Map<String, Set<String>> {
        val out = mutableMapOf<String, MutableSet<String>>()
        for (path in tree.paths) {
            val module = VALUES_FILE.matchEntire(path)?.groupValues?.get(1) ?: continue
            val text = tree.read(path) ?: continue
            val clean = XML_COMMENT.replace(text, "")
            RESOURCE_NAME.findAll(clean).forEach { out.getOrPut(module) { mutableSetOf() } += it.groupValues[2] }
        }
        return out
    }
}
