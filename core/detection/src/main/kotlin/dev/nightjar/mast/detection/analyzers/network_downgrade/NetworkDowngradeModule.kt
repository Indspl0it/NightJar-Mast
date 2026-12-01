package dev.nightjar.mast.detection.analyzers.network_downgrade

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the network downgrade analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
object NetworkDowngradeModule {
    @Provides
    @IntoMap
    @StringKey(NetworkDowngradeAnalyzer.ID)
    fun analyzer(): Analyzer = NetworkDowngradeAnalyzer()
}
