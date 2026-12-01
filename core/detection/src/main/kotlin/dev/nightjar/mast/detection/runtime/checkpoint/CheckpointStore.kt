package dev.nightjar.mast.detection.runtime.checkpoint

import dev.nightjar.mast.detection.runtime.exec.AnalyzerState

/**
 * One saved analyzer checkpoint: the state of one analyzer on one lane.
 *
 * It has the fields of the store's `analyzer_state` row. The app maps the device lane (SIM index
 * −1) to the row's all-SIMs value.
 *
 * @property analyzerId the descriptor ID.
 * @property simIndex the lane: the SIM index, or −1 for the device lane.
 * @property analyzerVersion the descriptor version that made the state. A state of another version
 *   is never restored.
 * @property state the [CheckpointCodec] bytes.
 * @property lastSeq the highest event sequence number the lane had handled at the save, or null.
 * @property checkpointMs the wall-clock time of the save, for the store and for display only.
 */
class CheckpointRecord(
    val analyzerId: String,
    val simIndex: Int,
    val analyzerVersion: Int,
    val state: ByteArray,
    val lastSeq: Long?,
    val checkpointMs: Long,
) {
    override fun equals(other: Any?): Boolean = this === other ||
        (
            other is CheckpointRecord &&
                analyzerId == other.analyzerId &&
                simIndex == other.simIndex &&
                analyzerVersion == other.analyzerVersion &&
                state.contentEquals(other.state) &&
                lastSeq == other.lastSeq &&
                checkpointMs == other.checkpointMs
            )

    override fun hashCode(): Int {
        var result = analyzerId.hashCode()
        result = 31 * result + simIndex
        result = 31 * result + analyzerVersion
        result = 31 * result + state.contentHashCode()
        result = 31 * result + (lastSeq?.hashCode() ?: 0)
        result = 31 * result + checkpointMs.hashCode()
        return result
    }

    override fun toString(): String =
        "CheckpointRecord($analyzerId, sim=$simIndex, v$analyzerVersion, ${state.size} bytes, lastSeq=$lastSeq)"
}

/**
 * Where checkpoints are kept. The detection module cannot depend on the store module, so the app
 * implements this port with the store's analyzer state table. Calls may throw; the checkpointer
 * catches the failure, counts it and tries again at the next save.
 */
interface CheckpointStore {
    /** Inserts each record, or replaces the record with the same analyzer ID and lane. */
    suspend fun write(records: List<CheckpointRecord>)

    /** Every record of the lane [simIndex]. */
    suspend fun read(simIndex: Int): List<CheckpointRecord>

    /** Removes the record of [analyzerId] on lane [simIndex]. Does nothing when there is none. */
    suspend fun delete(analyzerId: String, simIndex: Int)
}

/**
 * The states of one lane at one moment, for a save.
 *
 * @property simIndex the lane.
 * @property states the states to save, by analyzer ID. An active analyzer missing here has no
 *   state to keep (for example a sequence that started again), so its old record is removed.
 * @property activeIds the IDs of every analyzer active on the lane.
 * @property lastSeq the highest event sequence number the lane handled, or null.
 */
class LaneSnapshot(
    val simIndex: Int,
    val states: Map<String, AnalyzerState>,
    val activeIds: Set<String>,
    val lastSeq: Long?,
)
