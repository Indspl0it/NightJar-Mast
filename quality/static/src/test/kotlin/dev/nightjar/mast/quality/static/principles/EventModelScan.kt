package dev.nightjar.mast.quality.static.principles

import dev.nightjar.mast.quality.static.structure.SourceTree
import dev.nightjar.mast.quality.static.structure.StructureFinding

/**
 * One event model: detection (the analyzers and their runtime in `:core:detection`) and
 * `:core:policy` see only normalized events and capability IDs. Their production code names no
 * type from a backend, an OEM module or the bridge, in an import or as a qualified name.
 */
internal object EventModelScan {
    private val SCOPE = Regex("""^core/(detection|policy)/src/main/.+\.(kt|java)$""")
    private val FORBIDDEN = Regex("""\bdev\.nightjar\.mast\.(backend|oem|bridge)\.[\w.]*""")

    fun inScope(path: String): Boolean = SCOPE.matches(path)

    fun findings(tree: SourceTree): List<StructureFinding> {
        val out = mutableListOf<StructureFinding>()
        for (path in tree.paths) {
            if (!inScope(path)) continue
            val code = KotlinTypes.code(tree, path) ?: continue
            out += scan(path, code)
        }
        return out
    }

    fun scan(path: String, code: String): List<StructureFinding> =
        FORBIDDEN.findAll(code).map { match ->
            StructureFinding(
                "$path:${KotlinTypes.lineOf(code, match.range.first)}",
                "names ${match.value}. Detection and policy may use only normalized events and capability IDs",
            )
        }.toList()
}
