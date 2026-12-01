package dev.nightjar.mast.store.repo

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.store.AnalyzerStateStore
import dev.nightjar.mast.core.api.store.BackupManifestStore
import dev.nightjar.mast.core.api.store.BaselineStore
import dev.nightjar.mast.core.api.store.DownloadLogStore
import dev.nightjar.mast.core.api.store.TwoGPresenceStore
import dev.nightjar.mast.core.api.store.WifiFamiliarStore

/** Binds the learned-state stores of the shared repository interfaces to the encrypted store. */
@Module
@InstallIn(SingletonComponent::class)
abstract class RepoModuleB {
    @Binds
    abstract fun baselineStore(store: RoomBaselineStore): BaselineStore

    @Binds
    abstract fun analyzerStateStore(store: RoomAnalyzerStateStore): AnalyzerStateStore

    @Binds
    abstract fun backupManifestStore(store: RoomBackupManifestStore): BackupManifestStore

    @Binds
    abstract fun downloadLogStore(store: RoomDownloadLogStore): DownloadLogStore

    @Binds
    abstract fun wifiFamiliarStore(store: RoomWifiFamiliarStore): WifiFamiliarStore

    @Binds
    abstract fun twoGPresenceStore(store: RoomTwoGPresenceStore): TwoGPresenceStore
}
