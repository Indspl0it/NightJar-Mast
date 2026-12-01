package dev.nightjar.mast.enforcement.actions.nv_hardening

import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The values of the files of one feature just before one change.
 *
 * @property txn The journal transaction of the change, as text.
 * @property values Every file of the feature: its value as lower-case hexadecimal bytes, or null
 *   when the file did not exist.
 * @property held The [NvHardeningState.held] map before the change.
 */
@Serializable
data class NvSnapshot(
    val txn: String,
    val values: Map<String, String?>,
    val held: Map<String, String?>,
)

/**
 * What one modem hardening action remembers.
 *
 * @property held The value that each file had before NightJar first changed it (null: the file
 *   did not exist). Turning the feature off puts these back. A file that NightJar did not change is
 *   not here, so turning the feature off never changes a file that already had the protected value.
 * @property snapshots The newest snapshots, oldest first, at most [MAX_SNAPSHOTS]. A revert puts
 *   back the snapshot of its transaction.
 */
@Serializable
data class NvHardeningState(
    val held: Map<String, String?> = emptyMap(),
    val snapshots: List<NvSnapshot> = emptyList(),
) {
    /** The snapshot of [txn], or null when it is not kept. */
    fun snapshot(txn: String): NvSnapshot? = snapshots.lastOrNull { it.txn == txn }

    /** This state with [snapshot] added and [held] as the new held values. */
    fun with(snapshot: NvSnapshot, held: Map<String, String?>): NvHardeningState =
        NvHardeningState(held, (snapshots.filter { it.txn != snapshot.txn } + snapshot).takeLast(MAX_SNAPSHOTS))

    companion object {
        /** The most transactions that a revert can still undo. */
        const val MAX_SNAPSHOTS: Int = 32
    }
}

/** Keeps the [NvHardeningState] of each feature. */
interface NvHardeningMemoryStore {
    /** The state of [featureId], an empty state when nothing is stored, or null when it cannot be read. */
    suspend fun load(featureId: String): NvHardeningState?

    /** Stores [state] for [featureId]. True when it is on disk. */
    suspend fun save(featureId: String, state: NvHardeningState): Boolean
}

/**
 * [NvHardeningMemoryStore] with one JSON file per feature in [dir], written through a temporary
 * file and an atomic move. The folder is in the no-backup storage, so it never leaves the phone.
 */
class FileNvHardeningMemoryStore(private val dir: File, private val io: CoroutineDispatcher) : NvHardeningMemoryStore {
    override suspend fun load(featureId: String): NvHardeningState? = withContext(io) {
        val file = fileOf(featureId) ?: return@withContext null
        try {
            when {
                !file.exists() -> NvHardeningState()
                file.length() > MAX_FILE_BYTES -> null.also { NjLog.w(TAG, "The memory file of $featureId is too large.") }
                else -> JSON.decodeFromString(NvHardeningState.serializer(), file.readText())
            }
        } catch (e: IOException) {
            NjLog.w(TAG, "The memory file of $featureId cannot be read.", e)
            null
        } catch (e: SerializationException) {
            NjLog.w(TAG, "The memory file of $featureId is not valid.", e)
            null
        } catch (e: IllegalArgumentException) {
            NjLog.w(TAG, "The memory file of $featureId is not valid.", e)
            null
        }
    }

    override suspend fun save(featureId: String, state: NvHardeningState): Boolean = withContext(io) {
        val file = fileOf(featureId) ?: return@withContext false
        try {
            val text = JSON.encodeToString(NvHardeningState.serializer(), state)
            if (text.length > MAX_FILE_BYTES) return@withContext false
            file.parentFile?.mkdirs()
            val temp = File(file.path + TEMP_SUFFIX)
            temp.writeText(text)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (e: IOException) {
                temp.delete()
                throw e
            }
        } catch (e: IOException) {
            NjLog.w(TAG, "The memory file of $featureId cannot be written.", e)
            false
        } catch (e: SecurityException) {
            NjLog.w(TAG, "The memory file of $featureId cannot be written.", e)
            false
        }
    }

    /** The file of [featureId], or null for an ID that is not a plain lower snake case name. */
    private fun fileOf(featureId: String): File? =
        if (FEATURE_ID.matches(featureId)) File(dir, "$featureId.json") else null

    companion object {
        /** The largest memory file: 32 snapshots of 16 files with values of 4 KiB fit. */
        const val MAX_FILE_BYTES: Long = 8L * 1024 * 1024
        private const val TEMP_SUFFIX = ".tmp"
        private const val TAG = "NjNvHardeningMemory"
        private val FEATURE_ID = Regex("^[a-z][a-z0-9_]{0,63}$")
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
