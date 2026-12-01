package dev.nightjar.mast.detection.analyzers.good_radio_deregistration

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the deregistration-with-good-radio analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class GoodRadioDeregistrationModule {
    @Binds
    @IntoMap
    @StringKey(GoodRadioDeregistrationAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: GoodRadioDeregistrationAnalyzer): Analyzer
}
