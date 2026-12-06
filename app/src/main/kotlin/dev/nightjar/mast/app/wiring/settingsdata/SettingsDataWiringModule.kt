package dev.nightjar.mast.app.wiring.settingsdata

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.recorder.budget.RecorderBudget
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.PinRepository
import dev.nightjar.mast.app.wiring.recorder3.EncryptedSliceFiles
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.store.api.DataPackDao
import dev.nightjar.mast.ui.health.vm.StorageUseSource
import dev.nightjar.mast.ui.settings.data.HistoryStorageBreakdown
import dev.nightjar.mast.ui.settings.data.MapCacheControl
import dev.nightjar.mast.ui.settings.data.MapRegionSource
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import dev.nightjar.mast.downloader.DownloaderGraph
import dev.nightjar.mast.ui.settings.data.HistoryStorageSize
import dev.nightjar.mast.ui.settings.data.PinnedDataSource
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the read models of the Settings data sheets: the download log of the "Map data" sheet
 * (last download, downloaded areas and the request log), and the storage size of the "Keep
 * history" sheet, over the store database.
 */
@Module
@InstallIn(SingletonComponent::class)
object SettingsDataWiringModule {

    @Provides
    @Singleton
    fun downloadLogReader(dao: DownloadLogDao): DownloadLogReader = StoreDownloadLogReader(dao)

    /** The total history size: the store database plus the encrypted modem log slices. */
    @Provides
    fun historyStorageSize(use: StorageUseSource): HistoryStorageSize = HistoryStorageSize { use.bytes() }

    @Provides
    fun historyStorageBreakdown(
        storage: RecorderStorage,
        @ApplicationContext context: Context,
        @IoDispatcher io: CoroutineDispatcher,
    ): HistoryStorageBreakdown = StoreHistoryBreakdown(
        storage = storage,
        slicesFolder = { File(context.filesDir, EncryptedSliceFiles.FOLDER) },
        io = io,
    )

    @Provides
    fun mapRegionSource(dao: DataPackDao): MapRegionSource = StoreMapRegionSource(dao.observeBoxes())

    /** Clears the map regions through the downloader. The graph is built only when the user clears. */
    @Provides
    fun mapCacheControl(
        graph: Provider<DownloaderGraph>,
        @IoDispatcher io: CoroutineDispatcher,
    ): MapCacheControl = GraphMapCacheControl(graph = { graph.get() }, io = io)

    @Provides
    @Singleton
    fun pinnedDataSource(pins: PinRepository, budget: RecorderBudget): PinnedDataSource =
        RecorderPinnedDataSource(pins, budget)
}
