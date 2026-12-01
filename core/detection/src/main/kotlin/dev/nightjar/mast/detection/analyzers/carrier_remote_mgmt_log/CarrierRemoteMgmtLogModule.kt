package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the carrier remote-management log to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CarrierRemoteMgmtLogModule {
    @Binds
    @IntoMap
    @StringKey(CarrierRemoteMgmtLogAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: CarrierRemoteMgmtLogAnalyzer): Analyzer
}
