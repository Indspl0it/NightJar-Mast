package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorException
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.coroutines.cancellation.CancellationException

/**
 * A descriptor file that was not loaded.
 *
 * @property source The [AnalyzerAsset.name] of the file.
 * @property problems Every problem found, each with the YAML path of its field. Never empty.
 */
data class RejectedDescriptor(val source: String, val problems: List<LoadProblem>) {
    /** One line for each problem, each with the file name, for logs and the health screen. */
    val messages: List<String>
        get() = problems.map { "$source: $it" }
}

/**
 * The result of [DescriptorLoader.load].
 *
 * @property analyzers The compiled analyzers, in ID order.
 * @property rejected The files that were not loaded and the analyzer folders that could not be
 *   listed, in name order.
 * @property ignored The number of entries in the analyzer folder that do not match the glob.
 * @property unboundKotlin The IDs of Kotlin analyzers in the Hilt map that no descriptor file
 *   names, in ID order. They do not run.
 * @property listingError Why the analyzer folder could not be listed, or null when it could.
 * @property notBuilt The IDs of descriptors that name a Kotlin implementation that is not in the
 *   Hilt map, in ID order: the analyzer is not built into this app yet. They do not run and are not
 *   in [rejected], because the descriptor itself has no error.
 */
data class LoadResult(
    val analyzers: List<CompiledAnalyzer>,
    val rejected: List<RejectedDescriptor>,
    val ignored: Int,
    val unboundKotlin: List<String>,
    val listingError: String? = null,
    val notBuilt: List<String> = emptyList(),
) {
    /** The analyzer with [id], or null. */
    fun analyzer(id: String): CompiledAnalyzer? = analyzers.firstOrNull { it.id == id }
}

/**
 * Finds, reads, checks and compiles analyzer descriptors.
 *
 * Discovery is a glob: every entry directly inside the analyzer folder whose name ends in `.yaml`
 * (and does not start with a dot). There is no central list. Analyzer config files live in
 * another folder and are never read here.
 *
 * Each file is handled alone. A file that cannot be read, is too large, is not UTF-8, fails the
 * descriptor schema, has an ID that an earlier file already has, or does not compile is rejected
 * with its file name and the YAML path of each problem. It never stops the other files. The files
 * are handled in name order, so the result does not depend on the listing order.
 *
 * YAML anchors and aliases are refused: the descriptor reader keeps the YAML library default,
 * which rejects the first anchor or alias before any expansion, so a small file cannot expand
 * into a huge tree. The library has no nesting limit, so the loader rejects flow collections that
 * nest more than [YamlFlowDepth.MAX_DEPTH] levels before the library reads the file. The size
 * limit bounds block nesting, and a stack overflow still rejects only that file.
 *
 * The descriptors ship inside the app package, which the package signature already covers, so
 * the loader does no signature check of its own.
 *
 * @param source Where the descriptor files are.
 * @param compiler The compiler for each decoded descriptor.
 * @param maxFileBytes The largest file that is read, in bytes.
 * @param maxFiles The most descriptor files that are read. Files after that (in name order) are
 *   rejected.
 */
class DescriptorLoader(
    private val source: AnalyzerAssetSource,
    private val compiler: AnalyzerCompiler,
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    init {
        require(maxFileBytes >= 1) { "The file size limit must be 1 byte or more." }
        require(maxFiles >= 1) { "The file count limit must be 1 or more." }
    }

    /**
     * Loads every descriptor.
     *
     * @param kotlinAnalyzers The Kotlin analyzers from the Hilt map, keyed by descriptor ID.
     * @throws CancellationException only to pass on a cancellation.
     */
    fun load(kotlinAnalyzers: Map<String, Analyzer> = emptyMap()): LoadResult {
        val listing = try {
            source.list()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return LoadResult(emptyList(), emptyList(), 0, kotlinAnalyzers.keys.sorted(), "The analyzer folder cannot be listed: ${e.message}")
        } catch (e: RuntimeException) {
            return LoadResult(emptyList(), emptyList(), 0, kotlinAnalyzers.keys.sorted(), "The analyzer folder cannot be listed: ${e.message}")
        }

        val entries = listing.assets
        val matching = entries.filter { matchesGlob(it.fileName) }.sortedBy { it.name }
        val ignored = entries.size - matching.size
        val rejected = mutableListOf<RejectedDescriptor>()
        // A folder that could not be listed is reported by its name. The other folders still load.
        listing.unreadableRoots.forEach { root ->
            rejected += RejectedDescriptor(root.name, listOf(LoadProblem("", "The analyzer folder cannot be listed: ${root.message}")))
        }
        val byId = LinkedHashMap<String, Pair<String, AnalyzerDescriptor>>()

        matching.forEachIndexed { index, entry ->
            if (index >= maxFiles) {
                rejected += RejectedDescriptor(entry.name, listOf(LoadProblem("", "More than $maxFiles analyzer files. This file is not read.")))
                return@forEachIndexed
            }
            when (val decoded = decode(entry)) {
                is Decoded.Ok -> {
                    val earlier = byId[decoded.descriptor.id]
                    if (earlier != null) {
                        rejected += RejectedDescriptor(
                            entry.name,
                            listOf(LoadProblem("id", "The ID \"${decoded.descriptor.id}\" is already used by ${earlier.first}.")),
                        )
                    } else {
                        byId[decoded.descriptor.id] = entry.name to decoded.descriptor
                    }
                }
                is Decoded.Failed -> rejected += RejectedDescriptor(entry.name, decoded.problems)
            }
        }

        val analyzers = mutableListOf<CompiledAnalyzer>()
        val notBuilt = mutableListOf<String>()
        for ((_, pair) in byId) {
            val (name, descriptor) = pair
            if (descriptor.kotlinClassName != null && descriptor.id !in kotlinAnalyzers) {
                notBuilt += descriptor.id
                continue
            }
            when (val result = compileSafely(descriptor, name, kotlinAnalyzers)) {
                is CompileResult.Ok -> analyzers += result.analyzer
                is CompileResult.Failed -> rejected += RejectedDescriptor(name, result.problems)
            }
        }

        val named = byId.keys
        return LoadResult(
            analyzers = analyzers.sortedBy { it.id },
            rejected = rejected.sortedBy { it.source },
            ignored = ignored,
            unboundKotlin = kotlinAnalyzers.keys.filter { it !in named }.sorted(),
            notBuilt = notBuilt.sorted(),
        )
    }

    private fun compileSafely(
        descriptor: AnalyzerDescriptor,
        name: String,
        kotlinAnalyzers: Map<String, Analyzer>,
    ): CompileResult = try {
        compiler.compile(descriptor, name, kotlinAnalyzers)
    } catch (e: CancellationException) {
        throw e
    } catch (e: RuntimeException) {
        // The compiler returns problems and does not throw. Any exception is a fault, and the file
        // is still rejected, never loaded half-compiled.
        CompileResult.Failed(listOf(LoadProblem("", "The descriptor did not compile: ${e.message ?: e.javaClass.simpleName}")))
    }

    private sealed interface Decoded {
        data class Ok(val descriptor: AnalyzerDescriptor) : Decoded

        data class Failed(val problems: List<LoadProblem>) : Decoded
    }

    private fun decode(entry: AnalyzerAsset): Decoded {
        val text = when (val read = read(entry)) {
            is Read.Text -> read.text
            is Read.Failed -> return Decoded.Failed(listOf(LoadProblem("", read.message)))
        }
        // Very deep flow nesting is rejected before the YAML library reads it.
        val depth = YamlFlowDepth.scan(text)
        if (depth.maxDepth > YamlFlowDepth.MAX_DEPTH) {
            return Decoded.Failed(
                listOf(
                    LoadProblem(
                        "line ${depth.lineOfMax}",
                        "Flow collections ([...] and {...}) nest more than ${YamlFlowDepth.MAX_DEPTH} levels deep.",
                    ),
                ),
            )
        }
        return try {
            Decoded.Ok(AnalyzerDescriptorYaml.decode(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: AnalyzerDescriptorException) {
            val problems = e.problems.map { LoadProblem(it.path, it.message) }
            Decoded.Failed(problems.ifEmpty { listOf(LoadProblem("", e.message.orEmpty())) })
        } catch (e: RuntimeException) {
            Decoded.Failed(listOf(LoadProblem("", "The file is not a valid descriptor: ${e.message ?: e.javaClass.simpleName}")))
        } catch (e: StackOverflowError) {
            // Very deep YAML nesting. The file is rejected and the other files still load.
            Decoded.Failed(listOf(LoadProblem("", "The YAML is nested too deeply.")))
        }
    }

    private sealed interface Read {
        data class Text(val text: String) : Read

        data class Failed(val message: String) : Read
    }

    private fun read(entry: AnalyzerAsset): Read {
        val bounded: ByteArray? = try {
            entry.open().use { readBounded(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return Read.Failed("The file cannot be read: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: RuntimeException) {
            return Read.Failed("The file cannot be read: ${e.message ?: e.javaClass.simpleName}")
        }
        val bytes = bounded ?: return Read.Failed("The file is larger than $maxFileBytes bytes.")
        if (bytes.isEmpty()) return Read.Failed("The file is empty.")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (e: CharacterCodingException) {
            return Read.Failed("The file is not valid UTF-8 text.")
        }
        val withoutBom = text.removePrefix(BYTE_ORDER_MARK)
        if (withoutBom.isBlank()) return Read.Failed("The file is empty.")
        return Read.Text(withoutBom)
    }

    // Reads at most maxFileBytes + 1 bytes. Returns null when the stream has more than maxFileBytes.
    private fun readBounded(input: InputStream): ByteArray? {
        val limit = maxFileBytes
        val buffer = ByteArray(minOf(limit, CHUNK_BYTES).coerceAtLeast(1))
        val out = ByteArrayOutputStream(minOf(limit, CHUNK_BYTES))
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            if (total > limit) return null
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        /** The default largest descriptor file, in bytes. */
        const val DEFAULT_MAX_FILE_BYTES: Int = 64 * 1024

        /** The default most descriptor files. */
        const val DEFAULT_MAX_FILES: Int = 512

        private const val CHUNK_BYTES = 8 * 1024
        private val BYTE_ORDER_MARK: String = 0xFEFF.toChar().toString()
        private val GLOB = Regex("^[^./\\\\][^/\\\\]*\\.yaml$")

        /**
         * True when [fileName] matches the analyzer glob `*.yaml`: it ends in `.yaml`, does not
         * start with a dot and has no path separator. The match is case-sensitive, like the
         * asset file system.
         */
        fun matchesGlob(fileName: String): Boolean = GLOB.matches(fileName)
    }
}
