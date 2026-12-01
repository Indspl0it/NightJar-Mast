package dev.nightjar.mast.detection.analyzers.location_mismatch

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the location mismatch analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class LocationMismatchModule {
    @Binds
    @IntoMap
    @StringKey(LocationMismatchAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: LocationMismatchAnalyzer): Analyzer
}
