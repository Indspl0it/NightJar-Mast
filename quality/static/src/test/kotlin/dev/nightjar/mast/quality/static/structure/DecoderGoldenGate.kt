package dev.nightjar.mast.quality.static.structure

import dev.nightjar.mast.quality.static.hardban.SourceText

/**
 * Every backend decoder class needs a golden-frame fixture: the pair `<name>.frames.bin` and
 * `<name>.events.jsonl` in one folder under the test sources of the same module.
 *
 * A decoder class is a concrete class or object whose name ends with `Decoder`, declared in a
 * Kotlin file below `backend/<...>/src/main/<...>/decoder/`. Interfaces, abstract and sealed
 * classes are skipped.
 *
 * A fixture belongs to a decoder when its name, or the name of a folder that holds it, starts
 * with the decoder key: the class name without `Decoder`, in lower case, without `_` and `-`.
 * For `F3FrameDecoder` the key is `f3frame`, so `f3frame_attach.frames.bin` and
 * `f3_frame/attach.frames.bin` both count.
 */
internal object DecoderGoldenGate {
    private val DECODER_FILE = Regex("""^(backend/.+?)/src/main/.*/decoder/(.+/)?[^/]+\.kt$""")
    private val DECLARATION = Regex("""\b(class|object)\s+([A-Z][A-Za-z0-9_]*Decoder)\b""")
    private val SKIP_BEFORE = Regex("""\b(abstract|sealed|interface|annotation|enum)\s+(\w+\s+)*$""")
    const val FRAMES: String = ".frames.bin"
    const val EVENTS: String = ".events.jsonl"

    data class DecoderClass(val name: String, val path: String, val module: String)

    fun decoderClasses(tree: SourceTree): List<DecoderClass> {
        val out = mutableListOf<DecoderClass>()
        for (path in tree.paths) {
            val match = DECODER_FILE.matchEntire(path) ?: continue
            val text = tree.read(path) ?: continue
            val code = SourceText.stripComments(text)
            for (declaration in DECLARATION.findAll(code)) {
                val lineStart = code.lastIndexOf('\n', declaration.range.first) + 1
                if (SKIP_BEFORE.containsMatchIn(code.substring(lineStart, declaration.range.first))) continue
                out += DecoderClass(declaration.groupValues[2], path, match.groupValues[1])
            }
        }
        return out
    }

    /** The key that fixture names start with: lower case, no `_` or `-`, no `Decoder` suffix. */
    fun key(decoder: String): String = normalize(decoder.removeSuffix("Decoder").ifEmpty { decoder })

    private fun normalize(text: String): String = text.lowercase().filter { it.isLetterOrDigit() }

    fun check(tree: SourceTree): List<StructureFinding> {
        val findings = mutableListOf<StructureFinding>()
        for (decoder in decoderClasses(tree)) {
            val key = key(decoder.name)
            val testPrefix = "${decoder.module}/src/test/"
            val found = tree.paths.any { path ->
                if (!path.startsWith(testPrefix) || !path.endsWith(FRAMES)) return@any false
                val base = path.removeSuffix(FRAMES)
                if (!tree.exists(base + EVENTS)) return@any false
                val parts = base.removePrefix(testPrefix).split('/')
                parts.any { normalize(it).startsWith(key) }
            }
            if (!found) {
                val snake = decoder.name.removeSuffix("Decoder").ifEmpty { decoder.name }
                    .replace(Regex("([a-z0-9])([A-Z])"), "$1_$2").lowercase()
                findings += StructureFinding(
                    decoder.path,
                    "decoder ${decoder.name} has no golden-frame fixture. " +
                        "Add ${testPrefix}resources/<package path>/${snake}_<case>$FRAMES and ${snake}_<case>$EVENTS",
                )
            }
        }
        return findings
    }
}
