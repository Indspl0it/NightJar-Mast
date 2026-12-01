package dev.nightjar.mast.app.wiring.ports

import android.content.Context
import android.content.res.AssetManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * [FeatureCatalogFiles] in the app assets, folder [FeatureDescriptorSource.ASSET_DIRECTORY].
 * A file is read with a size limit, so a large file never fills the memory.
 */
class AssetFeatureCatalogFiles(private val assets: AssetManager) : FeatureCatalogFiles {
    override fun list(): List<String> = assets.list(FeatureDescriptorSource.ASSET_DIRECTORY)?.toList().orEmpty()

    override fun read(name: String, maxBytes: Int): String? {
        require('/' !in name && name != ".." && name.isNotEmpty()) { "Not a catalogue file name." }
        assets.open("${FeatureDescriptorSource.ASSET_DIRECTORY}/$name").use { input ->
            val buffer = ByteArray(maxBytes + 1)
            var total = 0
            while (total < buffer.size) {
                val read = input.read(buffer, total, buffer.size - total)
                if (read < 0) break
                total += read
            }
            if (total > maxBytes) return null
            return String(buffer, 0, total, Charsets.UTF_8)
        }
    }
}

/**
 * Binds the feature catalogue: [FeatureDescriptorSource] over the bundled feature files. Every
 * module that takes an optional catalogue now gets this one.
 *
 * The other ports of this group are bound elsewhere. For example, the log upload device port is
 * bound by the carrier app wiring ([dev.nightjar.mast.enforcement.actions.disable_log_upload.LogUploadDevice]).
 */
@Module
@InstallIn(SingletonComponent::class)
object PortsWiringModule {
    @Provides
    @Singleton
    fun featureDescriptorSource(@ApplicationContext context: Context): FeatureDescriptorSource =
        AssetFeatureDescriptorSource(AssetFeatureCatalogFiles(context.assets), Dispatchers.IO)
}
