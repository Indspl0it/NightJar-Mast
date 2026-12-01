package dev.nightjar.mast.enforcement.actions.disable_log_upload

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The item values right before one transaction, so that a revert of that transaction can put them
 * back. Item names are `pkg:<package>` and `set:<namespace>/<key>`. A null value is a setting that
 * did not exist.
 */
@Serializable
data class LogUploadSnapshot(
    val txn: String,
    val items: Map<String, String?>,
    val held: Map<String, String?>,
)

/**
 * What the action remembers.
 *
 * @property held The value that each item had before NightJar first changed it. Turning the action
 *   off puts these back. An item that NightJar did not change is not here, so the action never
 *   enables a package that the user disabled.
 * @property snapshots The newest snapshots, oldest first, at most [MAX_SNAPSHOTS].
 */
@Serializable
data class LogUploadMemoryState(
    val held: Map<String, String?> = emptyMap(),
    val snapshots: List<LogUploadSnapshot> = emptyList(),
) {
    fun snapshot(txn: String): LogUploadSnapshot? = snapshots.lastOrNull { it.txn == txn }

    /** This state with [snapshot] added, and the oldest snapshots dropped above the limit. */
    fun with(snapshot: LogUploadSnapshot, held: Map<String, String?>): LogUploadMemoryState =
        LogUploadMemoryState(held, (snapshots.filter { it.txn != snapshot.txn } + snapshot).takeLast(MAX_SNAPSHOTS))

    companion object {
        /** The most transactions that a revert can still undo. */
        const val MAX_SNAPSHOTS: Int = 32
    }
}

/** Keeps [LogUploadMemoryState]. */
interface LogUploadMemoryStore {
    /** The stored state, an empty state when nothing is stored, or null when it cannot be read. */
    suspend fun load(): LogUploadMemoryState?

    /** Stores [state]. True when it is on disk. */
    suspend fun save(state: LogUploadMemoryState): Boolean
}

/** [LogUploadMemoryStore] in one JSON file, written through a temporary file. */
class FileLogUploadMemoryStore(private val file: File, private val io: CoroutineDispatcher) : LogUploadMemoryStore {
    override suspend fun load(): LogUploadMemoryState? = withContext(io) {
        try {
            when {
                !file.exists() -> LogUploadMemoryState()
                file.length() > MAX_FILE_BYTES -> null.also { NjLog.w(TAG, "The memory file is too large.") }
                else -> JSON.decodeFromString(LogUploadMemoryState.serializer(), file.readText())
            }
        } catch (e: IOException) {
            NjLog.w(TAG, "The memory file cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The memory file is not valid.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The memory file is not valid.", e)
            null
        }
    }

    override suspend fun save(state: LogUploadMemoryState): Boolean = withContext(io) {
        try {
            val text = JSON.encodeToString(LogUploadMemoryState.serializer(), state)
            if (text.length > MAX_FILE_BYTES) return@withContext false
            file.parentFile?.mkdirs()
            val temp = File(file.path + TEMP_SUFFIX)
            temp.writeText(text)
            // File.renameTo does not replace an existing file on every platform. Files.move does.
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
        } catch (e: IOException) {
            NjLog.w(TAG, "The memory file cannot be written.", e)
            false
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The memory file cannot be written.", e)
            false
        }
    }

    companion object {
        const val MAX_FILE_BYTES: Long = 64 * 1024L
        private const val TEMP_SUFFIX = ".tmp"
        private const val TAG = "NjLogUploadMemory"
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
