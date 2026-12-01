package dev.nightjar.mast.detection.analyzers.invalid_identity

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/**
 * Adds the invalid identity analyzer to the Kotlin analyzer map, keyed by its descriptor ID. The
 * analyzer reads its descriptor from the app assets when the runtime first asks for it.
 */
@Module
@InstallIn(SingletonComponent::class)
object InvalidIdentityModule {
    @Provides
    @IntoMap
    @StringKey(InvalidIdentityAnalyzer.ID)
    fun analyzer(@ApplicationContext context: Context): Analyzer {
        val assets = context.assets
        return InvalidIdentityAnalyzer {
            assets.open(InvalidIdentityAnalyzer.ASSET).use { String(it.readBytes(), Charsets.UTF_8) }
        }
    }
}
