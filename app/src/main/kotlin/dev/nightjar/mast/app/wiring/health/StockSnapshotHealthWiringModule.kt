package dev.nightjar.mast.app.wiring.health

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.enforcement.snapshot.SnapshotReport
import dev.nightjar.mast.enforcement.snapshot.SnapshotState
import dev.nightjar.mast.enforcement.snapshot.StockSnapshotCoordinator
import dev.nightjar.mast.ui.health.vm.StockSnapshotSource
import dev.nightjar.mast.ui.health.vm.StockSnapshotStatus
import dev.nightjar.mast.ui.health.vm.StockSnapshotUi
import dev.nightjar.mast.core.api.read.JournalReader
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Gives the Health screen the saved copy of the phone settings, from the report that the snapshot
 * coordinator keeps from the bridge. The coordinator is read when the screen first collects.
 */
@Module
@InstallIn(SingletonComponent::class)
object StockSnapshotHealthWiringModule {
    @Provides
    @Singleton
    fun stockSnapshotSource(
        coordinator: Provider<StockSnapshotCoordinator>,
        journal: JournalReader,
    ): StockSnapshotSource = StockSnapshotSource {
        // The count comes from the journal, so it is true after a restart too: the committed
        // changes that nothing reverted and that have no saved old value.
        val unsavedCount = journal.revertible()
            .map { records -> records.count { it.prevValue == null && !it.prevAbsent } }
            .distinctUntilChanged()
        combine(coordinator.get().report, unsavedCount) { report, count ->
            report?.let { snapshotUiOf(it, count) }
        }.distinctUntilChanged()
    }
}

/** The Health terms of [report], with [unsavedChanges] changes that ran without a saved old value. */
internal fun snapshotUiOf(report: SnapshotReport, unsavedChanges: Int = 0): StockSnapshotUi = StockSnapshotUi(
    unsavedChanges = unsavedChanges,
    status = when (report.state) {
        SnapshotState.NONE -> StockSnapshotStatus.NONE
        SnapshotState.SEALED -> StockSnapshotStatus.SAVED
        SnapshotState.SEALED_PARTIAL -> StockSnapshotStatus.PARTIAL
        SnapshotState.DAMAGED -> StockSnapshotStatus.DAMAGED
        SnapshotState.NEWER_SCHEMA -> StockSnapshotStatus.NEWER
    },
    unreadCount = if (report.state == SnapshotState.SEALED_PARTIAL) report.unknownKeys.size else 0,
    earlierInstall = report.leftoverFromEarlierInstall,
)
