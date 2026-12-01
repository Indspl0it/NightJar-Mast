package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.service.detection.BaselineQuery

/**
 * Adds the identity exposure ratio analyzer to the Kotlin analyzer map, keyed by its descriptor ID.
 * The baselines are optional: until a module binds them, the analyzer has no baseline and gives no
 * finding. The uplink setup length and log code are optional too: the app binds them from the device
 * profile and the chipset data, and without both the analyzer counts no log headers.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ImsiExposureRatioModule {
    @Binds
    @IntoMap
    @StringKey(ImsiExposureRatioAnalyzer.ID)
    abstract fun bindAnalyzer(analyzer: ImsiExposureRatioAnalyzer): Analyzer

    @BindsOptionalOf
    abstract fun optionalBaselines(): BaselineQuery

    @BindsOptionalOf
    abstract fun optionalUplinkSetupLength(): UplinkSetupLength

    @BindsOptionalOf
    abstract fun optionalUplinkSetupLogCode(): UplinkSetupLogCode
}
