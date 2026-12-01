package dev.nightjar.mast.ui.protect.rules.modem

import kotlinx.coroutines.flow.StateFlow

/**
 * Runs the modem partition backup. The app binds it to the root bridge. The bridge only reads the
 * partitions; a run never changes the modem.
 *
 * A run copies every partition of the device profile backup list together, and records one backup
 * manifest per partition in the backup store when every partition was copied and verified. A run
 * goes on when the screen closes, so its result is not lost.
 */
interface ModemBackupRunner {
    /** The state of the newest run, or null before the first run in this process. */
    val state: StateFlow<ModemBackupRun?>

    /** Starts a run. Does nothing while a run is active. */
    fun start()
}

/**
 * Copies the newest complete backup off the bridge folder to a folder that the user can open. The
 * app binds it to the root bridge.
 */
fun interface ModemBackupExporter {
    /** Copies the backup and returns the result. Never throws, except for cancellation. */
    suspend fun export(): ModemBackupExport
}

/** The state of the backup copy. */
sealed interface ModemBackupExport {
    /** The copy runs now. */
    data object Running : ModemBackupExport

    /** The copy is complete. [path] is the destination folder. */
    data class Done(val path: String) : ModemBackupExport

    /** The copy did not complete. */
    data class Failed(val reason: ModemExportFailure) : ModemBackupExport
}

/** Why the backup copy did not complete. */
enum class ModemExportFailure {
    /** The root bridge is not connected. Nothing was copied. */
    BRIDGE_DOWN,

    /** No complete backup exists. */
    NO_BACKUP,

    /** The copy did not end in its time limit. */
    TIMEOUT,

    /** The bridge could not copy the files. */
    COPY_FAILED,
}

/** The state of one backup run. */
sealed interface ModemBackupRun {
    /**
     * The bridge copies [partitions] now, in this order.
     *
     * @property donePartitions The partitions copied and checked so far.
     * @property doneBytes The bytes read so far.
     * @property totalBytes The planned bytes to read, or 0 before the bridge knows the sizes.
     */
    data class Running(
        val partitions: List<String>,
        val donePartitions: Int = 0,
        val doneBytes: Long = 0L,
        val totalBytes: Long = 0L,
    ) : ModemBackupRun {
        /** The part read, 0 to 100, or null before the bridge knows the sizes. */
        val percent: Int?
            get() = if (totalBytes <= 0L) null else (doneBytes.coerceIn(0L, totalBytes) * 100 / totalBytes).toInt()
    }

    /**
     * Every partition was copied and verified, and the backup store has a manifest for each.
     *
     * @property atMs The time of the backup, the same for every partition of the run.
     */
    data class Done(val partitions: List<BackupPartition>, val atMs: Long) : ModemBackupRun

    /**
     * The run stopped. No manifest was recorded, so the previous backup state stays.
     *
     * @property partition The partition that failed, when one partition caused it.
     */
    data class Failed(val reason: ModemBackupFailure, val partition: String? = null) : ModemBackupRun
}

/** Why a backup run stopped. */
enum class ModemBackupFailure {
    /** The device profile lists no partition to back up for this phone. */
    NO_PARTITIONS,

    /** The root bridge is not connected. Nothing was sent. */
    BRIDGE_DOWN,

    /** The bridge refused the request, for example a partition that is not on its backup list. */
    REFUSED,

    /** The bridge is busy with another backup. */
    BUSY,

    /** The backup did not end in its time limit, or no answer came. No manifest was recorded. */
    TIMEOUT,

    /** The phone storage does not have room for the backup. */
    NO_SPACE,

    /** The bridge could not copy or verify a partition. */
    COPY_FAILED,

    /** The copy is done, but the app could not record it. */
    STORE_FAILED,
}
