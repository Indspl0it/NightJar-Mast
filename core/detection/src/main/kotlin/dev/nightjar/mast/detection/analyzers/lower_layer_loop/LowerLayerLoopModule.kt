package dev.nightjar.mast.detection.analyzers.lower_layer_loop

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the lower-layer loop analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class LowerLayerLoopModule {
    @Binds
    @IntoMap
    @StringKey(LowerLayerLoopAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: LowerLayerLoopAnalyzer): Analyzer
}
