package dev.nightjar.mast.ui.settings.data

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.DownloadLogStore
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.ui.settings.home.SettingsSheetContribution

/**
 * The history and map data sheets.
 *
 * The stores, the download log and the history size come from other modules. Until a module binds
 * them, the optional bindings are empty: the wipe and the request log say "Not available yet", and
 * the storage size is unknown.
 */
@Module
@InstallIn(SingletonComponent::class)
internal abstract class DataSheetsModule {
    @BindsOptionalOf
    abstract fun downloadLogReader(): DownloadLogReader

    @BindsOptionalOf
    abstract fun eventStore(): EventStore

    @BindsOptionalOf
    abstract fun sampleStore(): SampleStore

    @BindsOptionalOf
    abstract fun downloadLogStore(): DownloadLogStore

    @BindsOptionalOf
    abstract fun clock(): Clock

    @BindsOptionalOf
    abstract fun historyStorageSize(): HistoryStorageSize

    /** The size of the history by part. The app binds it; without it the sheet shows the total only. */
    @BindsOptionalOf
    abstract fun historyStorageBreakdown(): HistoryStorageBreakdown

    /** The map regions on this phone with their size. The app binds it. */
    @BindsOptionalOf
    abstract fun mapRegionSource(): MapRegionSource

    /** Clears the map regions on this phone. The app binds it; without it the sheet shows no clear control. */
    @BindsOptionalOf
    abstract fun mapCacheControl(): MapCacheControl

    /** The store of the recorder retention job. The app binds it. */
    @BindsOptionalOf
    abstract fun historyRetentionStore(): HistoryRetentionStore

    /** The pinned data and its release. The app binds it; without it the sheet says not available. */
    @BindsOptionalOf
    abstract fun pinnedDataSource(): PinnedDataSource

    @Binds
    abstract fun preferences(store: SharedDataPreferences): DataPreferences

    @Binds
    abstract fun wiper(wiper: StoreHistoryWiper): HistoryWiper

    @Binds
    @IntoSet
    abstract fun historySheet(sheet: HistorySheetContribution): SettingsSheetContribution

    @Binds
    @IntoSet
    abstract fun mapDataSheet(sheet: MapDataSheetContribution): SettingsSheetContribution

    @Binds
    @IntoSet
    abstract fun pinnedDataSheet(sheet: PinnedDataSheetContribution): SettingsSheetContribution
}
