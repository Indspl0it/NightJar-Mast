package dev.nightjar.mast.enforcement.backup

import java.io.File

/**
 * Copies one modem partition, through the bridge, into a folder in app-private storage. The
 * bridge only reads the partition. The backend implements it over the bridge connection.
 */
fun interface PartitionCopier {
    /**
     * Copies [partition] into [destDir] and gives the file with the SHA-256 and size that the
     * bridge calculated while it read the partition. It never writes outside [destDir].
     */
    suspend fun copy(partition: String, destDir: File): PartitionCopyResult
}

/** The result of one [PartitionCopier.copy]. */
sealed interface PartitionCopyResult {
    /**
     * @property file The copy in the destination folder.
     * @property sha256 The SHA-256 that the bridge calculated, as hexadecimal text.
     * @property sizeBytes The size that the bridge read.
     */
    data class Copied(val file: File, val sha256: String, val sizeBytes: Long) : PartitionCopyResult

    /** The copy failed. [reason] is a short stable key, for example `read_error` or `timeout`. */
    data class Failed(val reason: String) : PartitionCopyResult
}

/** Gives the size of a modem partition before the copy, so that the free space can be checked first. */
fun interface PartitionSizes {
    /** The size of [partition] in bytes, or null when it is not known. */
    suspend fun sizeOf(partition: String): Long?
}

/** Gives the extended build identifier of the modem firmware (`EXT_BUILD_ID`). */
fun interface ModemBuildSource {
    /** The current modem build, or null when it is not known now. */
    suspend fun currentBuild(): String?
}

/** Gives the partitions that the device profile lists for the backup (`backup_partitions`). */
fun interface BackupPartitionList {
    fun partitions(): List<String>
}

/**
 * The app-private storage of the backup images. Nothing in this module writes a backup image to
 * any other place. An export to another place is only the user's explicit action.
 */
interface BackupStorage {
    /** The app-private folder that holds every backup folder. */
    val root: File

    /** The free bytes in [root], or null when they cannot be read. */
    suspend fun freeBytes(): Long?

    /** Makes the folder [dir] inside [root]. Returns false when that fails. */
    suspend fun makeDir(dir: File): Boolean

    /** The SHA-256 of [file] as lower-case hexadecimal text, or null when it cannot be read. */
    suspend fun sha256(file: File): String?

    /** The size of [file] in bytes, or null when it does not exist. */
    suspend fun sizeOf(file: File): Long?

    /** Removes the incomplete backup folder [dir] after a failed run. Only folders inside [root]. */
    suspend fun discard(dir: File)
}
