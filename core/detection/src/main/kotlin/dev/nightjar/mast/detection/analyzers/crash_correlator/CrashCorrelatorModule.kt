package dev.nightjar.mast.detection.analyzers.crash_correlator

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the crash correlator to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CrashCorrelatorModule {
    @Binds
    @IntoMap
    @StringKey(CrashCorrelatorAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: CrashCorrelatorAnalyzer): Analyzer
}
