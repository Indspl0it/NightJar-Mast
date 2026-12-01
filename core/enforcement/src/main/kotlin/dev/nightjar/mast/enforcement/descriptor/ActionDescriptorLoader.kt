package dev.nightjar.mast.enforcement.descriptor

import dev.nightjar.mast.core.api.action.ActionPlugin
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
 * @property source The [ActionAsset.name] of the file.
 * @property problems Every problem found, each with the YAML path of its field. Never empty.
 */
data class RejectedAction(val source: String, val problems: List<DescriptorProblem>) {
    /** One line for each problem, each with the file name, for logs and the health screen. */
    val messages: List<String>
        get() = problems.map { "$source: $it" }
}

/**
 * The result of [ActionDescriptorLoader.load].
 *
 * @property descriptors The valid descriptors, in ID order.
 * @property rejected The files that were not loaded, in name order.
 * @property ignored The number of entries in the action folder that do not match the glob, for
 *   example the schema file.
 * @property unboundPlugins The IDs of action plug-ins that no descriptor names, in ID order. Such
 *   an action has no availability, so it never runs.
 * @property listingError Why the action folder could not be listed, or null when it could.
 */
data class ActionLoadResult(
    val descriptors: List<ActionDescriptor>,
    val rejected: List<RejectedAction>,
    val ignored: Int,
    val unboundPlugins: List<String>,
    val listingError: String? = null,
) {
    /** The descriptor with [id], or null. */
    fun descriptor(id: String): ActionDescriptor? = descriptors.firstOrNull { it.id == id }
}

/**
 * Finds, reads and checks action descriptors.
 *
 * Discovery is a glob: every entry directly inside the action folder whose name ends in `.yaml`
 * (and does not start with a dot). There is no central list.
 *
 * Each file is handled alone. A file is rejected with its file name and the YAML path of each
 * problem when it cannot be read, is too large or empty, is not UTF-8, nests flow collections too
 * deeply, fails the descriptor schema or the catalog checks, has a file name that is not its ID,
 * or has an ID that an earlier file already has. A rejected file never stops the other files. The
 * files are handled in name order, so the result does not depend on the listing order.
 *
 * When the action plug-ins are given, each descriptor must also match its plug-in (the plug-in
 * whose ID is the descriptor ID): the feature ID must be the same. A descriptor that does not
 * match is rejected, so its action is never available. A descriptor that no plug-in implements is
 * rejected too: an action with no code must never read as available.
 *
 * The app wiring must call `load(plugins)` with the real Hilt set of action plug-ins. Only the unit
 * test that checks the bundled files alone calls `load()` without plug-ins.
 *
 * The descriptors ship inside the app package, which the package signature already covers, so the
 * loader does no signature check of its own.
 *
 * @param source Where the descriptor files are.
 * @param maxFileBytes The largest file that is read, in bytes.
 * @param maxFiles The most descriptor files that are read. Files after that (in name order) are
 *   rejected.
 */
class ActionDescriptorLoader(
    private val source: ActionAssetSource,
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
     * @param plugins The action plug-ins from the Hilt set. The app must always pass them. Null
     *   skips the plug-in checks and is only for the unit test that checks the bundled files. An
     *   empty collection rejects every descriptor, because no action has code.
     * @throws CancellationException only to pass on a cancellation.
     */
    fun load(plugins: Collection<ActionPlugin>? = null): ActionLoadResult {
        val pluginIds = plugins?.map { it.meta.id }.orEmpty()
        val entries = try {
            source.list()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return ActionLoadResult(emptyList(), emptyList(), 0, pluginIds.distinct().sorted(), listingMessage(e))
        } catch (e: RuntimeException) {
            return ActionLoadResult(emptyList(), emptyList(), 0, pluginIds.distinct().sorted(), listingMessage(e))
        }

        val matching = entries.filter { matchesGlob(it.fileName) }.sortedBy { it.name }
        val ignored = entries.size - matching.size
        val rejected = mutableListOf<RejectedAction>()
        val byId = LinkedHashMap<String, Pair<String, ActionDescriptor>>()

        matching.forEachIndexed { index, entry ->
            if (index >= maxFiles) {
                rejected += RejectedAction(entry.name, listOf(DescriptorProblem("", "More than $maxFiles action files. This file is not read.")))
                return@forEachIndexed
            }
            when (val decoded = decode(entry)) {
                is Decoded.Failed -> rejected += RejectedAction(entry.name, decoded.problems)
                is Decoded.Ok -> {
                    val descriptor = decoded.descriptor
                    val expectedName = "${descriptor.id}.yaml"
                    val earlier = byId[descriptor.id]
                    when {
                        entry.fileName != expectedName -> rejected += RejectedAction(
                            entry.name,
                            listOf(DescriptorProblem("id", "The file name must be \"$expectedName\", the ID followed by .yaml.")),
                        )
                        earlier != null -> rejected += RejectedAction(
                            entry.name,
                            listOf(DescriptorProblem("id", "The ID \"${descriptor.id}\" is already used by ${earlier.first}.")),
                        )
                        else -> byId[descriptor.id] = entry.name to descriptor
                    }
                }
            }
        }

        val loaded = mutableListOf<ActionDescriptor>()
        if (plugins == null) {
            byId.values.forEach { (_, descriptor) -> loaded += descriptor }
        } else {
            val pluginsById = plugins.groupBy { it.meta.id }
            for ((name, descriptor) in byId.values) {
                val problems = bindingProblems(descriptor, pluginsById[descriptor.id].orEmpty())
                if (problems.isEmpty()) loaded += descriptor else rejected += RejectedAction(name, problems)
            }
        }

        return ActionLoadResult(
            descriptors = loaded.sortedBy { it.id },
            rejected = rejected.sortedBy { it.source },
            ignored = ignored,
            unboundPlugins = pluginIds.filter { it !in byId }.distinct().sorted(),
        )
    }

    private sealed interface Decoded {
        data class Ok(val descriptor: ActionDescriptor) : Decoded

        data class Failed(val problems: List<DescriptorProblem>) : Decoded
    }

    private fun decode(entry: ActionAsset): Decoded {
        val text = when (val read = read(entry)) {
            is Read.Text -> read.text
            is Read.Failed -> return Decoded.Failed(listOf(DescriptorProblem("", read.message)))
        }
        // Very deep flow nesting is rejected before the YAML library reads it.
        val depth = ActionYamlFlowDepth.scan(text)
        if (depth.maxDepth > ActionYamlFlowDepth.MAX_DEPTH) {
            return Decoded.Failed(
                listOf(
                    DescriptorProblem(
                        "line ${depth.lineOfMax}",
                        "Flow collections ([...] and {...}) nest more than ${ActionYamlFlowDepth.MAX_DEPTH} levels deep.",
                    ),
                ),
            )
        }
        return try {
            Decoded.Ok(ActionDescriptorYaml.decode(text))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ActionDescriptorException) {
            Decoded.Failed(e.problems.ifEmpty { listOf(DescriptorProblem("", e.message.orEmpty())) })
        } catch (e: RuntimeException) {
            Decoded.Failed(listOf(DescriptorProblem("", "The file is not a valid descriptor: ${e.message ?: e.javaClass.simpleName}")))
        } catch (e: StackOverflowError) {
            // Very deep block nesting. The file is rejected and the other files still load.
            Decoded.Failed(listOf(DescriptorProblem("", "The YAML is nested too deeply.")))
        }
    }

    private sealed interface Read {
        data class Text(val text: String) : Read

        data class Failed(val message: String) : Read
    }

    private fun read(entry: ActionAsset): Read {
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
        const val DEFAULT_MAX_FILE_BYTES: Int = 32 * 1024

        /** The default most descriptor files. */
        const val DEFAULT_MAX_FILES: Int = 256

        private const val CHUNK_BYTES = 8 * 1024
        private val BYTE_ORDER_MARK: String = 0xFEFF.toChar().toString()
        private val GLOB = Regex("^[^./\\\\][^/\\\\]*\\.yaml$")

        /**
         * True when [fileName] matches the action glob `*.yaml`: it ends in `.yaml`, does not
         * start with a dot and has no path separator. The match is case-sensitive, like the asset
         * file system.
         */
        fun matchesGlob(fileName: String): Boolean = GLOB.matches(fileName)

        /**
         * The problems of [descriptor] against the plug-ins whose ID is the descriptor ID. No
         * plug-in is a problem, because the action has no code. Two or more plug-ins with one ID
         * are a problem, because the engine cannot tell which one runs.
         */
        fun bindingProblems(descriptor: ActionDescriptor, plugins: List<ActionPlugin>): List<DescriptorProblem> {
            if (plugins.isEmpty()) {
                return listOf(DescriptorProblem("id", "No action plug-in has the ID \"${descriptor.id}\"."))
            }
            if (plugins.size > 1) {
                return listOf(DescriptorProblem("id", "${plugins.size} action plug-ins have the ID \"${descriptor.id}\". Exactly one must have it."))
            }
            val plugin = plugins.single()
            val problems = mutableListOf<DescriptorProblem>()
            if (plugin.featureId != descriptor.featureId) {
                problems += DescriptorProblem(
                    "feature_id",
                    "The plug-in serves the feature \"${plugin.featureId}\", but the descriptor names \"${descriptor.featureId}\".",
                )
            }
            return problems
        }

        private fun listingMessage(e: Exception): String =
            "The action folder cannot be listed: ${e.message ?: e.javaClass.simpleName}"
    }
}
