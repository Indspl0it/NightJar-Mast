package dev.nightjar.mast.detection.analyzers.weaker_2g_cipher

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the weaker cipher analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class Weaker2gCipherModule {
    @Binds
    @IntoMap
    @StringKey(Weaker2gCipherAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: Weaker2gCipherAnalyzer): Analyzer
}
