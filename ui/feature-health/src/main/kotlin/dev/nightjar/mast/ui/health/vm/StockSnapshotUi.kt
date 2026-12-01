package dev.nightjar.mast.ui.health.vm

import kotlinx.coroutines.flow.Flow

/** What the saved copy of the phone settings (the stock snapshot) lets NightJar do. */
enum class StockSnapshotStatus {
    /** No copy exists yet. NightJar saves one before its first change. */
    NONE,

    /** Every setting is saved. NightJar can put all of them back. */
    SAVED,

    /** Some settings could not be read. NightJar cannot put those back. */
    PARTIAL,

    /** The saved copy failed its check. NightJar cannot put the old settings back. */
    DAMAGED,

    /** The saved copy comes from a newer NightJar. This version does not change it. */
    NEWER,
}

/**
 * The saved copy of the phone settings, in the terms of the Health screen.
 *
 * @property status what the copy lets NightJar do.
 * @property unreadCount how many settings could not be read, for [StockSnapshotStatus.PARTIAL].
 * @property earlierInstall true when an earlier NightJar install left changes on this phone, so
 *   some saved settings may not be the settings from before NightJar.
 * @property unsavedChanges how many changes ran without a saved old value since the app started.
 *   NightJar cannot put those settings back.
 */
data class StockSnapshotUi(
    val status: StockSnapshotStatus,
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
 * The saved copy of the phone settings. The app binds it to the snapshot that the bridge keeps. The
 * Health screen shows a row only when a source is bound.
 */
fun interface StockSnapshotSource {
    /** The copy now, and again at each change. Null while the bridge has not answered. */
    fun snapshots(): Flow<StockSnapshotUi?>
}
