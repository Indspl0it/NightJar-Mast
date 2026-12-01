package dev.nightjar.mast.detection.analyzers.modem_client_audit

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the modem client audit analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ModemClientAuditModule {
    @Binds
    @IntoMap
    @StringKey(ModemClientAuditAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: ModemClientAuditAnalyzer): Analyzer
}
