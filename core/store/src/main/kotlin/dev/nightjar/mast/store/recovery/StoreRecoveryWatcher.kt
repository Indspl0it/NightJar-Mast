package dev.nightjar.mast.store.recovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/** Tells whether the database file itself is corrupt. A lost store key does not count. */
interface DatabaseCorruption {
    /** True after SQLCipher reported the database file as corrupt, until the next open works. */
    val databaseCorrupt: StateFlow<Boolean>
}

/**
 * Starts [StoreRecovery] when the database file is reported corrupt.
 *
 * Only a corrupt file starts a recovery ([DatabaseCorruption.databaseCorrupt]). A store key that
 * is lost or cannot be read also makes the store health `CORRUPT`, but it never starts a recovery:
 * the database was never opened, and moving it aside would lose healthy data.
 *
 * At start, the watcher first runs a recovery that an earlier process deferred, unless the caller
 * ran it already. The app starts the watcher once, early, before the first database use.
 */
class StoreRecoveryWatcher(
    private val corruption: DatabaseCorruption,
    private val recovery: StoreRecovery,
) {
    private var job: Job? = null

    /**
     * Starts watching in [scope]. A second call while the watcher runs does nothing.
     *
     * @param runPending false when the caller already ran [StoreRecovery.recoverPending].
     */
    @Synchronized
    fun start(scope: CoroutineScope, runPending: Boolean = true): Job {
        job?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            if (runPending) recovery.recoverPending()
            corruption.databaseCorrupt
                .filter { it }
                .collect { recovery.recover() }
        }.also { job = it }
    }
}
