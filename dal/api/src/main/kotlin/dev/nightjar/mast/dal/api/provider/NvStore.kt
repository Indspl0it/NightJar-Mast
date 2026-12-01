package dev.nightjar.mast.dal.api.provider

import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvAllowListEntry
import dev.nightjar.mast.dal.api.model.NvEntry
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.model.NvStat
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * Reads and changes modem setting files.
 *
 * Every change goes through the bridge writer: the IMEI item is never written, the current value
 * is compared with [ExpectPrev] when the caller gives one, and the new value is read back. A
 * profile entry gives the encoding and the size of a setting file. Every
 * change takes a journal transaction, so that Restore everything can put the old value back. When
 * the old value cannot be saved, the change still applies and the result says so
 * ([ControlResult.Done.oldValueNotSaved]).
 *
 * @since apiLevel 1
 */
public interface NvStore : Plugin {
    /** The setting files that the device profile allows. It serves the modem setting screens. */
    public fun allowList(): List<NvAllowListEntry>

    /** Reads one setting file. It serves the modem file read capability and the backup check. */
    public suspend fun read(path: String): NvReadResult

    /** Reads the metadata of one setting file, or null when the file does not exist. */
    public suspend fun stat(path: String): NvStat?

    /** Lists one directory of the modem file system. It serves the modem file read capability. */
    public suspend fun list(dir: String): List<NvEntry>

    /**
     * Writes one setting file. It serves the modem setting write control and the protective
     * actions that need a modem setting, for example the drive-test report block.
     *
     * @param expectPrev The value that the file must have before the write.
     * @param txn The journal transaction that records the write for revert.
     */
    public suspend fun write(
        path: String,
        bytes: ByteArray,
        expectPrev: ExpectPrev,
        txn: TxnId,
    ): ControlResult

    /**
     * Deletes one setting file. It serves the modem setting delete control, for example to return
     * a setting to the firmware default.
     *
     * @param expectPrev The value that the file must have before the delete.
     * @param txn The journal transaction that records the delete for revert.
     */
    public suspend fun delete(path: String, expectPrev: ExpectPrev, txn: TxnId): ControlResult
}
