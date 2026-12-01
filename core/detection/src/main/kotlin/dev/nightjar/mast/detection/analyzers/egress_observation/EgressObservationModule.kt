package dev.nightjar.mast.detection.analyzers.egress_observation

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the egress observation analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class EgressObservationModule {
    @Binds
    @IntoMap
    @StringKey(EgressObservationAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: EgressObservationAnalyzer): Analyzer
}
