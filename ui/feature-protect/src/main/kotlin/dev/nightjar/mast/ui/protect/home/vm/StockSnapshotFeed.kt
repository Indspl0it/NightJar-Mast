package dev.nightjar.mast.ui.protect.home.vm

import kotlinx.coroutines.flow.Flow

/** What the stock snapshot (the saved copy of the phone settings from before NightJar) lets Restore everything do. */
enum class StockSnapshotState {
    /** No copy exists yet. NightJar saves one before its first change. */
    NONE,

    /** Every setting is saved. Restore everything can put all of them back. */
    SAVED,

    /** Some settings could not be read. Restore everything cannot put those back. */
    PARTIAL,

    /** The saved copy failed its check. Restore everything cannot put the old settings back. */
    DAMAGED,

    /** The saved copy comes from a newer NightJar. This version reads it and does not change it. */
    NEWER,
}

/**
 * The stock snapshot, in the terms of the Protect screen.
 *
 * @property state what the copy lets Restore everything do.
 * @property unreadCount how many settings could not be read, for [StockSnapshotState.PARTIAL].
 * @property earlierInstall true when an earlier NightJar install left changes on this phone, so some
 *   saved settings can differ from the settings before NightJar.
 * @property unsavedChanges how many changes ran without a saved old value since the app started.
 */
data class StockSnapshotView(
    val state: StockSnapshotState,
    val unreadCount: Int = 0,
    val earlierInstall: Boolean = false,
    val unsavedChanges: Int = 0,
) {
    init {
        require(unreadCount >= 0) { "A count cannot be negative." }
        require(unsavedChanges >= 0) { "A count cannot be negative." }
    }
}

/**
 * The stock snapshot source of Protect. The app binds it to the snapshot that the bridge keeps.
 * Protect shows the snapshot row only when a source is bound and it has answered.
 */
fun interface StockSnapshotFeed {
    /** The copy now, and again at each change. Null while the bridge has not answered. */
    fun snapshots(): Flow<StockSnapshotView?>
}
