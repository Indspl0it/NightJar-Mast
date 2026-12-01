package dev.nightjar.mast.app.wiring.settingsdata

import dev.nightjar.mast.ui.settings.data.HistoryStorageSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.CoroutineContext

/**
 * The disk space of the store database: the database file and its write-ahead log, shared memory
 * and rollback journal files, when they exist.
 *
 * The size is null (not known) when the database file does not exist yet or cannot be read. It is
 * never 0 for a store that cannot be seen.
 *
 * @param databaseFile gives the database file. It is called on [io], because the platform can touch
 *   the disk to find the database folder.
 */
class DatabaseHistoryStorageSize(
    private val databaseFile: () -> File,
    private val io: CoroutineContext = Dispatchers.IO,
) : HistoryStorageSize {

    override suspend fun bytes(): Long? = withContext(io) {
        try {
            val main = databaseFile()
            if (!main.isFile) return@withContext null
            SIDE_FILES.fold(main.length()) { total, suffix ->
                val side = File(main.path + suffix)
                val length = if (side.isFile) side.length() else 0L
                if (length > Long.MAX_VALUE - total) Long.MAX_VALUE else total + length
            }
        } catch (_: SecurityException) {
            null
        }
    }

    companion object {
        /** The side files that SQLite keeps next to a database. */
        val SIDE_FILES: List<String> = listOf("-wal", "-shm", "-journal")
    }
}
