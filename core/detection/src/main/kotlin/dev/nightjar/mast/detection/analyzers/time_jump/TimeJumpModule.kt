package dev.nightjar.mast.detection.analyzers.time_jump

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the time-jump analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class TimeJumpModule {
    @Binds
    @IntoMap
    @StringKey(TimeJumpAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: TimeJumpAnalyzer): Analyzer
}
