package dev.nightjar.mast.detection.analyzers.short_lived_cell

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer

/** Adds the short-lived cell analyzer to the Kotlin analyzer map, keyed by its descriptor ID. */
@Module
@InstallIn(SingletonComponent::class)
object ShortLivedCellModule {
    @Provides
    @IntoMap
    @StringKey(ShortLivedCellAnalyzer.ID)
    fun analyzer(): Analyzer = ShortLivedCellAnalyzer()
}
