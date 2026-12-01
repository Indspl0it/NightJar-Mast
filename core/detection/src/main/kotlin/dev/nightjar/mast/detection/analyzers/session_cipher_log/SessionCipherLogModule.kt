package dev.nightjar.mast.detection.analyzers.session_cipher_log

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the session cipher logger to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
abstract class SessionCipherLogModule {
    @Binds
    @IntoMap
    @StringKey(SessionCipherLogAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: SessionCipherLogAnalyzer): Analyzer
}
