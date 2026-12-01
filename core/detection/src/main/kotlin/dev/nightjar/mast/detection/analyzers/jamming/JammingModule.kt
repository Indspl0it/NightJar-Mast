package dev.nightjar.mast.detection.analyzers.jamming

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.service.detection.IncidentFeed

/**
 * Adds the jamming analyzer to the Kotlin analyzer map, keyed by its descriptor ID. The incident
 * feed is optional: without it the analyzer never reports the emergency-reach reason. The analyzer
 * reads it through a provider, so the feed can depend on the analyzers without a cycle.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class JammingModule {
    @Binds
    @IntoMap
    @StringKey(JammingAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: JammingAnalyzer): Analyzer

    @BindsOptionalOf
    abstract fun optionalIncidentFeed(): IncidentFeed
}
