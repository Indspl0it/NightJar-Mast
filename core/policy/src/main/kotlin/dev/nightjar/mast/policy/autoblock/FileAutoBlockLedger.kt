package dev.nightjar.mast.policy.autoblock

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The saved state of the automatic block in a JSON file in the no-backup folder of the app.
 *
 * A write goes to a temporary file first and then replaces the file, so a crash leaves the old state
 * or the new one. A missing file, a file larger than [MAX_FILE_BYTES] or a file that is not valid
 * reads as empty. A record that is not valid is skipped. At most [MAX_SUPPRESSIONS] suppressions and
 * [MAX_WATCHES] watches are kept: the newest suppressions win.
 *
 * @param file the ledger file.
 * @param io the dispatcher for file access. The app injects its IO dispatcher.
 */
class FileAutoBlockLedger(
    private val file: File,
    private val io: CoroutineDispatcher,
) : AutoBlockLedger {
    override suspend fun load(): AutoBlockLedgerState = withContext(io) {
        try {
            if (!file.isFile) return@withContext AutoBlockLedgerState()
            if (file.length() > MAX_FILE_BYTES) {
                NjLog.w(TAG, "The auto-block file is too large and is ignored.")
                return@withContext AutoBlockLedgerState()
            }
            clean(JSON.decodeFromString(AutoBlockLedgerState.serializer(), file.readText(Charsets.UTF_8)))
        } catch (e: IOException) {
            NjLog.w(TAG, "The auto-block file cannot be read.", e)
            AutoBlockLedgerState()
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The auto-block file is not valid and is ignored.", e)
            AutoBlockLedgerState()
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The auto-block file is not valid and is ignored.", e)
            AutoBlockLedgerState()
        }
    }

    override suspend fun save(state: AutoBlockLedgerState): Boolean = withContext(io) {
        try {
            val folder = file.absoluteFile.parentFile ?: throw IOException("The auto-block file has no folder.")
            if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The auto-block folder cannot be made.")
            val temp = File(folder, file.name + TEMP_SUFFIX)
            temp.writeText(JSON.encodeToString(AutoBlockLedgerState.serializer(), clean(state)), Charsets.UTF_8)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
            true
        } catch (e: IOException) {
            NjLog.w(TAG, "The auto-block file cannot be written.", e)
            false
        }
    }

    companion object {
        /** The largest file that is read. */
        const val MAX_FILE_BYTES: Long = 256 * 1024

        /** The most suppressions that are kept. */
        const val MAX_SUPPRESSIONS: Int = 1000

        /** The most watches that are kept. */
        const val MAX_WATCHES: Int = 16

        private const val TEMP_SUFFIX: String = ".tmp"
        private const val TAG: String = "FileAutoBlockLedger"
        private val JSON = Json { ignoreUnknownKeys = true }

        /**
         * [state] without records that are not valid, without duplicates, and within the caps. A watch
         * needs a SIM index of 0 or more and a canonical cell key. A suppression needs a canonical cell key.
         */
        fun clean(state: AutoBlockLedgerState): AutoBlockLedgerState {
            val watches = state.watches
                .filter { it.sim >= 0 && CellKeys.isValid(it.cellKey) }
                .distinctBy { it.sim }
                .take(MAX_WATCHES)
            val suppressions = state.suppressions
                .filter { CellKeys.isValid(it.cellKey) && it.atMs >= 0 }
                .distinctBy { it.cellKey to it.area }
                .sortedByDescending { it.atMs }
                .take(MAX_SUPPRESSIONS)
            return AutoBlockLedgerState(watches, suppressions)
        }
    }
}
