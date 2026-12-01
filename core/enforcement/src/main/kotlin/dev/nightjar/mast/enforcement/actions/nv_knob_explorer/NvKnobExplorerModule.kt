package dev.nightjar.mast.enforcement.actions.nv_knob_explorer

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.backup.ModemBuildSource

/**
 * Declares the optional inputs of [NvKnobExplorer]. The app binds the modem file store, the
 * catalogue asset ([AssetKnobCatalogSource]), the carrier defaults and the modem build source.
 * Without the store the explorer reports that it is not available; without the others it shows
 * less, never a guess.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class NvKnobExplorerModule {
    @BindsOptionalOf
    abstract fun nvStore(): NvStore

    @BindsOptionalOf
    abstract fun knobCatalogSource(): KnobCatalogSource

    @BindsOptionalOf
    abstract fun carrierDefaults(): CarrierDefaults

    @BindsOptionalOf
    abstract fun modemBuildSource(): ModemBuildSource
}
