package dev.nightjar.mast.replay.pipeline.correlation

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAsset
import dev.nightjar.mast.detection.runtime.compile.AnalyzerAssetSource
import java.io.IOException

/**
 * The analyzer descriptors of the app, by ID and version, for the signal classifier.
 *
 * It is built once, off the main thread, from the same `analyzers/` asset folder that the detector
 * scheduler loads. Each `.yaml` entry is decoded on its own: an entry that cannot be read or
 * decoded is skipped and counted, so its findings get "unknown analyzer" and never raise a
 * verdict. The lookup itself reads only memory.
 *
 * @property skipped the entries that could not be read or decoded.
 * @property listingFailed true when the folder could not be listed at all.
 */
class DescriptorIndex private constructor(
    private val byKey: Map<Pair<String, Int>, AnalyzerDescriptor>,
    val skipped: Int,
    val listingFailed: Boolean,
) : DescriptorLookup {

    /** The number of descriptors in the index. */
    val size: Int get() = byKey.size

    override fun descriptorFor(analyzerId: String, version: Int): AnalyzerDescriptor? = byKey[analyzerId to version]

    companion object {
        /** The most bytes read from one descriptor file. A larger file is skipped. */
        const val MAX_DESCRIPTOR_BYTES: Int = 256 * 1024

        /** Builds the index from [source]. It never throws for a bad entry. */
        fun build(source: AnalyzerAssetSource): DescriptorIndex {
            val listing = try {
                source.list()
            } catch (_: IOException) {
                return DescriptorIndex(emptyMap(), skipped = 0, listingFailed = true)
            }
            val byKey = LinkedHashMap<Pair<String, Int>, AnalyzerDescriptor>()
            var skipped = 0
            for (asset in listing.assets.filter { it.fileName.endsWith(".yaml") }.sortedBy { it.name }) {
                val descriptor = read(asset)
                if (descriptor == null) {
                    skipped++
                    continue
                }
                // Two files with the same ID and version are a packaging error: keep the first.
                byKey.putIfAbsent(descriptor.id to descriptor.version, descriptor)
            }
            return DescriptorIndex(byKey, skipped, listingFailed = listing.unreadableRoots.isNotEmpty())
        }

        /** Builds the index from [descriptors], for tests and replay. */
        fun of(descriptors: Collection<AnalyzerDescriptor>): DescriptorIndex =
            DescriptorIndex(descriptors.associateBy { it.id to it.version }, skipped = 0, listingFailed = false)

        @Suppress("TooGenericExceptionCaught")
        private fun read(asset: AnalyzerAsset): AnalyzerDescriptor? {
            return try {
                val bytes = asset.open().use { it.readNBytes(MAX_DESCRIPTOR_BYTES + 1) }
                if (bytes.size > MAX_DESCRIPTOR_BYTES) return null
                AnalyzerDescriptorYaml.decode(String(bytes, Charsets.UTF_8))
            } catch (_: IOException) {
                null
            } catch (_: Exception) {
                // A descriptor that does not decode never classifies a finding.
                null
            }
        }
    }
}
