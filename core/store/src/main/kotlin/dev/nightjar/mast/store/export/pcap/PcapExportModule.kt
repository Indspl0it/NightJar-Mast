package dev.nightjar.mast.store.export.pcap

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.service.platform.ExportFormat

/** Contributes the PCAP export to the set of export formats. */
@Module
@InstallIn(SingletonComponent::class)
abstract class PcapExportModule {
    @Binds
    @IntoSet
    abstract fun pcapGsmtap(format: PcapGsmtapFormat): ExportFormat
}
