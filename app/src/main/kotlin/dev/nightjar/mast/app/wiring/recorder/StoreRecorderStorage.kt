package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.recorder.budget.StorageUsage
import dev.nightjar.mast.store.size.StoreSizes
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject

/**
 * The recorder storage port over the store's table size and trim service.
 *
 * - [usage] gives the bytes of the tables, pinned rows included. A failure of the store (for
 *   example a table the database does not have) goes up, so the budget shows the use as not known,
 *   never as zero.
 * - [deleteOldestUnpinned] trims the lowest-priority rows first (samples first, events last) and
 *   never deletes a row inside a pin or a row that an open or saved incident references.
 * - [pinnedBytes] gives the bytes of the pinned data. A store failure goes up, so the size reads
 *   as not known.
 */
class StoreRecorderStorage @Inject constructor(
    private val sizes: StoreSizes,
) : RecorderStorage {

    override suspend fun usage(tables: List<String>): StorageUsage {
        val usage = sizes.usage(tables)
        return StorageUsage(bytes = usage.bytes, oldestMs = usage.oldestMs)
    }

    override fun changes(tables: List<String>): Flow<Unit> = sizes.changes(tables)

    override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long =
        if (bytesToFree <= 0L) 0L else sizes.trimOldestUnpinned(tables, bytesToFree)

    override suspend fun pinnedBytes(): Long = sizes.pinnedBytes().coerceAtLeast(0L)
}
