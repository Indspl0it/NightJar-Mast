package dev.nightjar.mast.store.db

import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.StoreHealthSink
import dev.nightjar.mast.store.crypto.StoreKeyException
import dev.nightjar.mast.store.crypto.isCorruption
import dev.nightjar.mast.store.recovery.DatabaseCorruption
import dev.nightjar.mast.store.recovery.StoreKeyLoss
import dev.nightjar.mast.store.writer.CommitRecovered
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The one [StoreHealth] of the app. The crypto layer reports to it as its [StoreHealthSink].
 *
 * Rules:
 * - The state starts as `OPEN`. Room opens the database on first use, and the first open reports
 *   its result at once, so a failure shows on first use. The UI does not show a false alarm before
 *   that.
 * - `OPEN` replaces every state: the database opened, so it is usable. Two exceptions: while
 *   [storeKeyLost] is true, no `OPEN` report (a writer commit or a database open) lowers the state,
 *   so the start-fresh notice stays; and an `OPEN` from the writer after a failure (cause
 *   [CommitRecovered]) does not end `CORRUPT` while [databaseCorrupt] is true. A commit that works
 *   proves only that the database takes writes.
 * - `CORRUPT` replaces every state. Only `OPEN` ends it.
 * - `RECOVERING` does not replace `CORRUPT`. A later retry that fails for a temporary reason (for
 *   example a full disk) must not hide a lost key or a corrupt file from the user.
 * - [report] never blocks and never throws. It is safe from any thread.
 *
 * [databaseCorrupt] is true only after a `CORRUPT` report whose cause is a corrupt database file
 * (SQLCipher's corruption error or callback). Only proof that the file is sound ends it: a good
 * database open or a finished recovery (an `OPEN` report with any cause except [CommitRecovered]).
 * A routine commit does not end it, so the recovery still runs. A lost or unreadable store key also
 * reports `CORRUPT`, so the user sees it, but it never sets [databaseCorrupt]: rebuilding the
 * database cannot bring a key back, and it would move a healthy file aside.
 *
 * [storeKeyLost] is true only after a `CORRUPT` report whose cause is a store secret that is missing
 * or cannot be unwrapped while data keyed with it exists. Such a loss cannot end by itself: a
 * missing secret is never made again while its data exists, and an unusable one stays unusable.
 * No `OPEN` report proves that the lost secret reads again (a database open or a commit proves only
 * the database key), so no report clears it. It ends with "start fresh", which removes the data
 * and keys and starts a new process with a new monitor.
 */
@Singleton
class StoreHealthMonitor @Inject constructor() : StoreHealth, StoreHealthSink, DatabaseCorruption, StoreKeyLoss {

    private val mutable = MutableStateFlow(StoreHealth.State.OPEN)
    private val corrupt = MutableStateFlow(false)
    private val keyLost = MutableStateFlow(false)

    override val state: StateFlow<StoreHealth.State> = mutable.asStateFlow()

    override val databaseCorrupt: StateFlow<Boolean> = corrupt.asStateFlow()

    override val storeKeyLost: StateFlow<Boolean> = keyLost.asStateFlow()

    /** The cause is not kept: it can hold file paths. Only its kind is read. */
    override fun report(state: StoreHealth.State, cause: Throwable?) {
        val routineCommit = state == StoreHealth.State.OPEN && cause is CommitRecovered
        when (state) {
            StoreHealth.State.OPEN -> if (!routineCommit) corrupt.value = false
            StoreHealth.State.CORRUPT -> {
                if (isDatabaseCorruption(cause)) corrupt.value = true
                if (isKeyLoss(cause)) keyLost.value = true
            }
            StoreHealth.State.RECOVERING -> Unit
        }
        mutable.update { current ->
            when {
                // A lost key ends only with start fresh: no open report lowers the state.
                state == StoreHealth.State.OPEN && keyLost.value -> StoreHealth.State.CORRUPT
                // A routine commit does not prove that a corrupt file is sound.
                routineCommit && current == StoreHealth.State.CORRUPT && corrupt.value -> StoreHealth.State.CORRUPT
                else -> next(current, state)
            }
        }
    }

    internal companion object {
        /** The state after a report of [reported] while the state is [current]. */
        fun next(current: StoreHealth.State, reported: StoreHealth.State): StoreHealth.State =
            if (current == StoreHealth.State.CORRUPT && reported == StoreHealth.State.RECOVERING) {
                StoreHealth.State.CORRUPT
            } else {
                reported
            }

        /**
         * True when [cause] says the database file is corrupt, and no store key error is in its
         * cause chain. Null (cause not known) is not a corruption: recovery never runs on a guess.
         */
        fun isDatabaseCorruption(cause: Throwable?): Boolean {
            if (cause == null) return false
            val keyError = generateSequence(cause) { it.cause }.take(MAX_CAUSES).any { it is StoreKeyException }
            return !keyError && isCorruption(cause)
        }

        /**
         * True when the cause chain of [cause] holds a store key error that says the secret is
         * missing or unusable. A Keystore that is only busy, or a read error, is not a key loss.
         */
        fun isKeyLoss(cause: Throwable?): Boolean =
            generateSequence(cause) { it.cause }.take(MAX_CAUSES).any {
                it is StoreKeyException &&
                    (it.reason == StoreKeyException.Reason.SECRET_MISSING || it.reason == StoreKeyException.Reason.SECRET_INVALID)
            }

        private const val MAX_CAUSES = 16
    }
}
