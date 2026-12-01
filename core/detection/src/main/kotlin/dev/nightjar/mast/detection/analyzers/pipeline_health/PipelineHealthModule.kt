package dev.nightjar.mast.detection.analyzers.pipeline_health

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the pipeline health analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class PipelineHealthModule {
    @Binds
    @IntoMap
    @StringKey(PipelineHealthAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: PipelineHealthAnalyzer): Analyzer
}
