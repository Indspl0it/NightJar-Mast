package dev.nightjar.mast.app.wiring.research

import android.annotation.SuppressLint
import android.content.Context
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import java.io.IOException

/**
 * The analyzer descriptors that ship in the app, read once from the `analyzers/` asset folder
 * that the detector scheduler loads.
 *
 * Each file is decoded on its own: a file that cannot be read, is too large or does not decode
 * is left out, never guessed. Two files with the same ID and version keep the first. Reading
 * touches files, so call [all] off the main thread.
 */
class BundledDescriptors(private val loader: () -> List<AnalyzerDescriptor>) {

    private val loaded: List<AnalyzerDescriptor> by lazy { loader() }

    /** Every bundled descriptor, sorted by ID, then version. */
    fun all(): List<AnalyzerDescriptor> = loaded

    /** The descriptor of [analyzerId] at [version], or null when the app does not ship it. */
    fun find(analyzerId: String, version: Int): AnalyzerDescriptor? =
        loaded.firstOrNull { it.id == analyzerId && it.version == version }

    companion object {
        /** The most bytes read from one descriptor file. */
        const val MAX_FILE_BYTES: Int = 256 * 1024

        /** The most descriptor files read. */
        const val MAX_FILES: Int = 512

        private const val YAML = ".yaml"

        /** Reads every descriptor of [source]. It never throws for a bad file or a bad folder. */
        @Suppress("TooGenericExceptionCaught")
        fun read(source: AnalyzerAssetSource): List<AnalyzerDescriptor> {
            val listing = try {
                source.list()
            } catch (_: IOException) {
                return emptyList()
            }
            val out = LinkedHashMap<Pair<String, Int>, AnalyzerDescriptor>()
            listing.assets.filter { it.fileName.endsWith(YAML) }.sortedBy { it.name }.take(MAX_FILES).forEach { asset ->
                val descriptor = try {
                    val bytes = asset.open().use { it.readNBytes(MAX_FILE_BYTES + 1) }
                    if (bytes.size > MAX_FILE_BYTES) null else AnalyzerDescriptorYaml.decode(String(bytes, Charsets.UTF_8))
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    // A descriptor that does not decode is left out.
                    null
                }
                if (descriptor != null) out.putIfAbsent(descriptor.id to descriptor.version, descriptor)
            }
            return out.values.sortedWith(compareBy({ it.id }, { it.version }))
        }
    }
}

/** Looks up an app string by its resource key, the form that descriptors use. */
fun interface StringLookup {
    /** The text of [key], or null when the app has no such string. */
    fun text(key: String): String?

    companion object {
        /** The app resources. Descriptor strings live in the merged resources of the app. */
        fun of(context: Context): StringLookup = StringLookup { key -> context.stringFor(key) }

        @SuppressLint("DiscouragedApi")
        private fun Context.stringFor(key: String): String? {
            if (key.isBlank()) return null
            val id = resources.getIdentifier(key, "string", packageName)
            return if (id == 0) null else runCatching { getString(id) }.getOrNull()
        }
    }
}
