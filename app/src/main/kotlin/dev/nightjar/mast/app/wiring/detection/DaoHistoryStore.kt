package dev.nightjar.mast.app.wiring.detection

import dev.nightjar.mast.detection.runtime.checkpoint.HistoryRecord
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryStore
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.Blob

/**
 * Keeps the long-lived analyzer history in the store's analyzer history table.
 *
 * The row key is the analyzer ID and the lane: the SIM index, or the table's all-SIMs value for the
 * device lane (the same mapping as [DaoCheckpointStore]). A row that is larger than the store limit
 * is removed at the read and told to [log], so it is reported one time and never read into memory.
 * Store failures are passed on; the checkpointer counts them and writes the same history again at
 * the next save.
 */
internal class DaoHistoryStore(
    private val dao: AnalyzerHistoryDao,
    private val log: DetectionLog,
) : HistoryStore {
    override suspend fun write(records: List<HistoryRecord>) {
        dao.upsertAll(
            records.map {
                AnalyzerHistoryRow(
                    simSlot = DaoCheckpointStore.simIdOf(it.simIndex),
                    analyzerId = it.analyzerId,
                    codecVersion = it.historyVersion,
                    payload = Blob.of(it.payload),
                    updatedAtMs = it.updatedMs,
                )
            },
        )
    }

    override suspend fun read(simIndex: Int): List<HistoryRecord> {
        val slot = DaoCheckpointStore.simIdOf(simIndex)
        val removed = dao.deleteOversized(slot)
        if (removed > 0) log.log("Removed $removed analyzer history rows of SIM lane $simIndex that were over the size limit.", null)
        return dao.forSlot(slot).map {
            HistoryRecord(
                analyzerId = it.analyzerId,
                simIndex = simIndex,
                historyVersion = it.codecVersion,
                payload = it.payload.toByteArray(),
                updatedMs = it.updatedAtMs,
            )
        }
    }

    override suspend fun delete(analyzerId: String, simIndex: Int) {
        dao.delete(analyzerId, DaoCheckpointStore.simIdOf(simIndex))
    }
}
