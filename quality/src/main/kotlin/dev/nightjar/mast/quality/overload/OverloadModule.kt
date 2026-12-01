package dev.nightjar.mast.quality.overload

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/**
 * Adds the busy analyzer to the Kotlin analyzers of the detection runtime, keyed by its descriptor
 * ID. The `:quality` module is a debug-only dependency of the app, so only debug builds get this
 * binding, the analyzer and its descriptor asset.
 */
@Module
@InstallIn(SingletonComponent::class)
public abstract class OverloadModule {
    @Binds
    @IntoMap
    @StringKey(BusyAnalyzer.ID)
    public abstract fun bindBusyAnalyzer(analyzer: BusyAnalyzer): Analyzer
}
