package dev.nightjar.mast.store.wipe

import java.io.File

/** What a wipe removes. */
sealed interface WipeScope {
    /** The text of the `wipe_log` row of this scope, or null for [RemoveAll], which leaves no row. */
    val logText: String?

    /**
     * Deletes the rows older than [days] days in every history table, and their capture files. Rows
     * inside a pin, rows of an open incident and rows that an incident keeps stay.
     */
    data class OlderThan(val days: Int) : WipeScope {
        init {
            require(days in 1..MAX_DAYS) { "The age must be from 1 to $MAX_DAYS days: $days" }
        }

        override val logText: String get() = "$OLDER_THAN_PREFIX$days"
    }

    /** Deletes one closed incident: its child rows, its pins, the raw frames of its pins and its capture files. */
    data class Incident(val incidentId: Long) : WipeScope {
        override val logText: String get() = INCIDENT
    }

    /**
     * Deletes all history: every table except the ones that Restore everything needs, every capture
     * file and every export. Learning starts again, because the baselines go too.
     */
    data object AllHistory : WipeScope {
        override val logText: String get() = ALL_HISTORY
    }

    /** Deletes every table and every file of the app and destroys the store keys. It leaves no record. */
    data object RemoveAll : WipeScope {
        override val logText: String? get() = null
    }

    companion object {
        /** The longest age that [OlderThan] accepts: 100 years. */
        const val MAX_DAYS: Int = 36_500
        const val OLDER_THAN_PREFIX: String = "older_than:"
        const val INCIDENT: String = "incident"
        const val ALL_HISTORY: String = "all_history"
    }
}

/** The result of a wipe. */
sealed interface WipeResult {
    /**
     * The wipe finished.
     *
     * @property deletedRows The rows deleted, over all tables.
     * @property deletedFiles The capture and export files deleted.
     * @property ringCleared True when the bridge cleared its event ring, false when it did not answer,
     *   null when the scope does not clear the ring or no bridge is in this build.
     * @property vacuumed True when `VACUUM` ran. Only the full history wipe runs it.
     * @property resumed True when this run finished a wipe that a process stop interrupted.
     */
    data class Done(
        val scope: WipeScope,
        val deletedRows: Long,
        val deletedFiles: Int,
        val ringCleared: Boolean?,
        val vacuumed: Boolean,
        val resumed: Boolean,
    ) : WipeResult

    /**
     * Everything was removed. The process must end now, because the database is closed and the keys
     * are gone.
     *
     * @property keysDestroyed True when no Keystore key of the app remains.
     * @property leftoverFiles Files or folders that could not be deleted.
     */
    data class RemovedAll(val keysDestroyed: Boolean, val leftoverFiles: Int, val resumed: Boolean) : WipeResult

    /** App lock is on and the user did not authenticate. Nothing changed. */
    data object NotAuthorized : WipeResult

    /** A committed enforcement change is still active, or the journal cannot be read. Nothing changed. */
    data object EnforcementActive : WipeResult

    /** "Start fresh" was asked, but no store key is lost. Nothing changed. */
    data object KeyNotLost : WipeResult

    /** The incident is still open. Nothing changed. */
    data object IncidentOpen : WipeResult

    /** No incident has this ID. Nothing changed. */
    data object IncidentNotFound : WipeResult

    /** Another wipe is running. Nothing changed. */
    data object AlreadyRunning : WipeResult

    /**
     * The wipe stopped on an error. When [resumable] is true, the wipe is recorded as not finished and
     * [SecureWiper.resumeInterrupted] finishes it. The message never holds an identifier.
     */
    data class Failed(val error: String, val resumable: Boolean) : WipeResult
}

/** Asks for a fresh app-lock authentication. It returns true at once when app lock is off. */
fun interface WipeAuthorizer {
    suspend fun authorize(): Boolean
}

/** Asks the bridge to remove every event from its ring buffer. */
fun interface BridgeRingClearer {
    /** Returns true when the bridge confirmed the clear. It never throws for a bridge that does not answer. */
    suspend fun clearRing(): Boolean
}

/** Destroys the keys that protect the store, so that the remaining flash blocks cannot be read. */
fun interface KeyShredder {
    /** Returns true when no key of the app remains. It never throws. */
    fun destroyKeys(): Boolean
}

/** The wall clock of the wipe log, in UTC epoch milliseconds. */
fun interface WipeClock {
    fun nowMs(): Long
}

/**
 * The storage that "Remove all NightJar data" empties.
 *
 * @property roots Every folder whose content the app owns. The roots themselves stay.
 * @property keepNames Names of direct children of a root that are never touched, for example the
 *   native library link.
 * @property marker The file that records an interrupted removal. It is deleted last.
 * @property closeDatabase Closes the store database before its files go.
 */
class AppStorage(
    val roots: List<File>,
    val keepNames: Set<String>,
    val marker: File,
    val closeDatabase: () -> Unit,
)
