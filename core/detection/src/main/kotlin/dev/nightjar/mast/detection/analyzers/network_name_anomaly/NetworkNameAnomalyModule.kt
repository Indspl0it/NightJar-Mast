package dev.nightjar.mast.detection.analyzers.network_name_anomaly

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the network name analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NetworkNameAnomalyModule {
    @Binds
    @IntoMap
    @StringKey(NetworkNameAnomalyAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: NetworkNameAnomalyAnalyzer): Analyzer
}
