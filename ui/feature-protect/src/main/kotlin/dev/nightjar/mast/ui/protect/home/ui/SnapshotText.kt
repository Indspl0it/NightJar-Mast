package dev.nightjar.mast.ui.protect.home.ui

import android.content.Context
import dev.nightjar.mast.ui.protect.R
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotState
import dev.nightjar.mast.ui.protect.home.vm.StockSnapshotView
import dev.nightjar.mast.ui.protect.rules.modem.ModemBackup

/**
 * The line of the stock snapshot row: what Restore everything can put back, then the changes that ran
 * without a saved old value and an earlier install that left changes, when there are any.
 */
internal fun snapshotLine(context: Context, view: StockSnapshotView): String {
    val res = context.resources
    val base = when (view.state) {
        StockSnapshotState.NONE -> context.getString(R.string.protect_snapshot_none)
        StockSnapshotState.SAVED -> context.getString(R.string.protect_snapshot_saved)
        StockSnapshotState.PARTIAL -> res.getQuantityString(R.plurals.protect_snapshot_partial, view.unreadCount, view.unreadCount)
        StockSnapshotState.DAMAGED -> context.getString(R.string.protect_snapshot_damaged)
        StockSnapshotState.NEWER -> context.getString(R.string.protect_snapshot_newer)
    }
    val unsaved = view.unsavedChanges.takeIf { it > 0 }
        ?.let { res.getQuantityString(R.plurals.protect_snapshot_unsaved, it, it) }
    val earlier = context.getString(R.string.protect_snapshot_earlier).takeIf { view.earlierInstall }
    return listOfNotNull(base, unsaved, earlier).joinToString(" · ")
}

/** The partitions of the newest modem backup, by name, for example "fsg, modemst1, modemst2". Null when there is no backup. */
internal fun backupPartitionsLine(backup: ModemBackup): String? =
    (backup as? ModemBackup.Present)?.partitions?.map { it.name }?.sorted()?.joinToString(", ")?.takeIf { it.isNotEmpty() }
