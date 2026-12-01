package dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the call forwarding watchdog to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class CallForwardingWatchdogModule {
    @Binds
    @IntoMap
    @StringKey(CallForwardingWatchdogAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: CallForwardingWatchdogAnalyzer): Analyzer
}
