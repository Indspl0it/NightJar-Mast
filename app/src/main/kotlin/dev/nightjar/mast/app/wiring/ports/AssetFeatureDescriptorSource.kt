package dev.nightjar.mast.app.wiring.ports

import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** Reads the files of the bundled feature catalogue. */
interface FeatureCatalogFiles {
    /** The file names in the catalogue folder. Empty when the folder does not exist. */
    @Throws(IOException::class)
    fun list(): List<String>

    /** The text of [name], or null when it is longer than [maxBytes]. */
    @Throws(IOException::class)
    fun read(name: String, maxBytes: Int): String?
}

/**
 * [FeatureDescriptorSource] over the bundled feature catalogue: the YAML files in the asset folder
 * [FeatureDescriptorSource.ASSET_DIRECTORY].
 *
 * - The catalogue is read once, at the first call, off the main thread, and kept.
 * - A file is left out, with a log line, when it is too large, is not valid (the decoder checks
 *   every rule of the descriptor), or does not have the file name of its ID. A second descriptor
 *   with the same ID is left out. At most [MAX_FILES] files are read.
 * - When the folder cannot be listed, the result is empty and not kept, so the next call tries
 *   again. A folder that does not exist gives an empty catalogue.
 */
class AssetFeatureDescriptorSource(
    private val files: FeatureCatalogFiles,
    private val io: CoroutineDispatcher,
) : FeatureDescriptorSource {
    private val mutex = Mutex()

    @Volatile
    private var loaded: List<FeatureDescriptor>? = null

    override suspend fun descriptors(): List<FeatureDescriptor> {
        loaded?.let { return it }
        return mutex.withLock {
            loaded ?: withContext(io) { read() }?.also { loaded = it } ?: emptyList()
        }
    }

    /** Reads every file. Null when the folder cannot be listed. */
    private fun read(): List<FeatureDescriptor>? {
        val names = try {
            files.list()
        } catch (e: IOException) {
            NjLog.w(TAG, "The feature catalogue cannot be listed.", e)
            return null
        }
        val yaml = names.filter { it.endsWith(SUFFIX) }.sorted()
        if (yaml.size > MAX_FILES) {
            NjLog.w(TAG, "The feature catalogue has ${yaml.size} files; only $MAX_FILES are read.")
        }
        val out = LinkedHashMap<String, FeatureDescriptor>()
        for (name in yaml.take(MAX_FILES)) {
            val descriptor = decode(name) ?: continue
            when {
                FeatureDescriptorSource.fileNameFor(descriptor.id) != name ->
                    NjLog.w(TAG, "The feature file $name does not have the name of its ID; it is left out.")
                descriptor.id in out -> NjLog.w(TAG, "The feature ${descriptor.id} is in two files; $name is left out.")
                else -> out[descriptor.id] = descriptor
            }
        }
        return out.values.toList()
    }

    private fun decode(name: String): FeatureDescriptor? = try {
        val text = files.read(name, MAX_FILE_BYTES)
        if (text == null) {
            NjLog.w(TAG, "The feature file $name is too large; it is left out.")
            null
        } else {
            FeatureDescriptorYaml.decode(text)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The feature file $name is not valid; it is left out.", e)
        null
    }

    companion object {
        /** The most files that the catalogue reads. */
        const val MAX_FILES: Int = 512

        /** The largest feature file. */
        const val MAX_FILE_BYTES: Int = 64 * 1024

        private const val SUFFIX = ".yaml"
        private const val TAG = "NjFeatureCatalog"
    }
}
