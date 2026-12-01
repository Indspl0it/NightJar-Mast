package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.recorder.budget.RecorderStorage
import dev.nightjar.mast.recorder.budget.StorageUsage
import java.io.IOException
import javax.inject.Inject

/**
 * Not bound any more: [StoreRecorderStorage] is the recorder storage port. This file stays until
 * its removal is approved.
 *
 * The recorder storage port while the store gives no table size and trim service to other
 * modules. The store's database types are internal to it, so the app cannot measure or trim the
 * tables itself.
 *
 * All calls throw [IOException]. The budget counts the failure and shows the use of each
 * category as not known, never as zero. The size caps still hold: the store's daily retention
 * job applies the cap of each recorder retention rule (see [KeepHistoryChoice.rules]).
 */
class UnavailableRecorderStorage @Inject constructor() : RecorderStorage {

    override suspend fun usage(tables: List<String>): StorageUsage =
        throw IOException("The store gives no table sizes yet.")

    override suspend fun deleteOldestUnpinned(tables: List<String>, bytesToFree: Long): Long =
        throw IOException("The store gives no table trim yet.")

    override suspend fun pinnedBytes(): Long =
        throw IOException("The store gives no table sizes yet.")
}
