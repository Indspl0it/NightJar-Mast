package dev.nightjar.mast.detection.analyzers.unciphered_call

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the unciphered call analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class UncipheredCallModule {
    @Binds
    @IntoMap
    @StringKey(UncipheredCallAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: UncipheredCallAnalyzer): Analyzer
}
