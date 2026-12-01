package dev.nightjar.mast.detection.analyzers.sim_swap

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the SIM swap analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SimSwapModule {
    @Binds
    @IntoMap
    @StringKey(SimSwapAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: SimSwapAnalyzer): Analyzer
}
