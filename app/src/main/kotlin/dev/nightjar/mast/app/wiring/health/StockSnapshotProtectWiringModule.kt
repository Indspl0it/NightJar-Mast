package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.ui.health.vm.StockSnapshotSource
import dev.nightjar.mast.ui.health.vm.StockSnapshotStatus
import dev.nightjar.mast.ui.health.vm.StockSnapshotUi
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotFeed
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import kotlinx.coroutines.flow.map
import javax.inject.Singleton

/**
 * Gives the Protect screen the stock snapshot that Restore everything puts back. It reads the same
 * source as StockSnapshotHealthWiringModule, so both screens show the same copy and the coordinator runs once.
 */
@Module
@InstallIn(SingletonComponent::class)
object StockSnapshotProtectWiringModule {
    @Provides
    @Singleton
    fun stockSnapshotFeed(source: StockSnapshotSource): StockSnapshotFeed = StockSnapshotFeed {
        source.snapshots().map { ui -> ui?.let(::snapshotViewOf) }
    }
}

/** The Protect terms of the snapshot [ui]. */
internal fun snapshotViewOf(ui: StockSnapshotUi): StockSnapshotView = StockSnapshotView(
    state = when (ui.status) {
        StockSnapshotStatus.NONE -> StockSnapshotState.NONE
        StockSnapshotStatus.SAVED -> StockSnapshotState.SAVED
        StockSnapshotStatus.PARTIAL -> StockSnapshotState.PARTIAL
        StockSnapshotStatus.DAMAGED -> StockSnapshotState.DAMAGED
        StockSnapshotStatus.NEWER -> StockSnapshotState.NEWER
    },
    unreadCount = ui.unreadCount,
    earlierInstall = ui.earlierInstall,
    unsavedChanges = ui.unsavedChanges,
)
