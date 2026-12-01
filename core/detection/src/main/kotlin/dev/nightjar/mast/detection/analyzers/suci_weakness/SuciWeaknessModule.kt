package dev.nightjar.mast.detection.analyzers.suci_weakness

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the SIM ID hiding weakness analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
object SuciWeaknessModule {
    @Provides
    @IntoMap
    @StringKey(SuciWeaknessAnalyzer.ID)
    fun analyzer(): Analyzer = SuciWeaknessAnalyzer()
}
