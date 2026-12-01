package dev.nightjar.mast.recorder.slice

import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.QmdlChunk
import nightjar.contract.v1.QmdlWindowRequest
import java.io.OutputStream

/**
 * The bridge port of the slice writer. The app joins it to the bridge client, which sends the
 * request over the bridge socket and emits the answer chunks in the order that they come.
 */
fun interface QmdlBridge {
    /**
     * Sends [request] and emits its answer chunks. The flow throws when the bridge cannot be
     * reached or a chunk does not come in time. The bridge only reads its ring for this request.
     */
    fun window(request: QmdlWindowRequest): Flow<QmdlChunk>
}

/**
 * One element for each raw modem log record that the app receives. The slice writer appends to a
 * running slice after a number of these records, and checks the clock at each one to close a slice
 * whose end has passed. It replaces a timer. The app joins it to the event bus.
 */
fun interface RawFrameSignal {
    /** A cold flow of one element per record. It runs while the writer collects it. */
    fun frames(): Flow<Unit>
}

/**
 * The file port of the slice writer. The app joins it to the encrypted files of the store, in the
 * slice folder of the app files. Each file is encrypted with the app's file key, which the
 * Android Keystore wraps, so a slice file is unreadable without that key. The plaintext never
 * touches the disk.
 */
interface SliceFiles {
    /**
     * Makes the file [fileName] and opens it for writing. Closing the stream finishes the file.
     * Throws [java.io.IOException] when the file cannot be made.
     */
    fun create(fileName: String): OutputStream

    /** Deletes [fileName]. Returns false when it does not exist. */
    fun delete(fileName: String): Boolean
}

/**
 * One raw_slices row, as the slice writer makes it. The fields follow the table columns. The app
 * maps it to the store row.
 *
 * @property id the row ID, or 0 before the insert.
 * @property kind always [SliceKeys.KIND_QMDL] from this writer.
 * @property fromMs the wall-clock start of the window.
 * @property toMs the wall-clock end of the part written so far.
 * @property fileName the file name in the slice folder.
 * @property sizeBytes the plaintext bytes written so far.
 * @property sha256 the SHA-256 of the plaintext in lower-case hex. Empty until the slice is complete.
 * @property incidentId the incident of the slice, or null for an on-demand slice.
 * @property reason [SliceKeys.REASON_INCIDENT] or [SliceKeys.REASON_ON_DEMAND].
 * @property state [SliceKeys.STATE_WRITING], [SliceKeys.STATE_COMPLETE] or [SliceKeys.STATE_FAILED].
 * @property createdMs when the writer started the slice.
 */
data class SliceRow(
    val id: Long = 0L,
    val kind: String = SliceKeys.KIND_QMDL,
    val fromMs: Long,
    val toMs: Long,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val incidentId: Long?,
    val reason: String,
    val state: String,
    val createdMs: Long,
)

/** The key values of the raw_slices columns that the writer sets. */
object SliceKeys {
    const val KIND_QMDL: String = "qmdl"
    const val REASON_INCIDENT: String = "incident"
    const val REASON_ON_DEMAND: String = "on_demand"
    const val STATE_WRITING: String = "writing"
    const val STATE_COMPLETE: String = "complete"
    const val STATE_FAILED: String = "failed"
}

/** The store port of the slice writer. The app joins it to the raw_slices table. */
interface SliceStore {
    /** Inserts [row] and returns its ID. */
    suspend fun insert(row: SliceRow): Long

    /** Replaces the row with the ID of [row]. Returns false when it does not exist (any more). */
    suspend fun update(row: SliceRow): Boolean

    /** The total size of the slices that belong to no incident. */
    suspend fun unpinnedBytes(): Long

    /** The rows in the state [SliceKeys.STATE_WRITING]. */
    suspend fun writing(): List<SliceRow>

    /** True when [incidentId] has a slice in the state [SliceKeys.STATE_COMPLETE]. */
    suspend fun hasCompleteSlice(incidentId: Long): Boolean
}
