package dev.nightjar.mast.app.wiring.enforcement

import dev.nightjar.mast.enforcement.backup.BackupPartitionList

/**
 * The backup partitions of the device profile that matches this phone.
 *
 * The profile is read once. No matching profile, or a read that fails, gives an empty list: the
 * backup then stops with "no partitions" and every modem settings write stays refused. A failed
 * read is tried again at the next call.
 *
 * @param read The backup partitions of the matching signed profile, or null when no profile matches.
 */
class ProfileBackupPartitions(private val read: () -> List<String>?) : BackupPartitionList {
    private val lock = Any()
    private var cached: List<String>? = null

    override fun partitions(): List<String> = synchronized(lock) {
        cached?.let { return it }
        val list = try {
            read()
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            return emptyList()
        } ?: emptyList()
        return list.toList().also { cached = it }
    }
}
