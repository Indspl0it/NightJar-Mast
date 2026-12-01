package dev.nightjar.mast.app.wiring.detection

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
import dev.nightjar.mast.detection.runtime.checkpoint.CheckpointRecord
import dev.nightjar.mast.detection.runtime.checkpoint.CheckpointStore
import dev.nightjar.mast.store.api.ALL_SIMS
import dev.nightjar.mast.store.api.AnalyzerStateDao
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.Blob

/**
 * Keeps analyzer checkpoints in the store's analyzer state table.
 *
 * The row key is the analyzer ID and the lane: the SIM index, or the table's all-SIMs value for
 * the device lane. The table has no "all rows of one lane" query, so [read] asks for each loaded
 * analyzer in turn. A saved state of an analyzer that is no longer loaded is never read, except the
 * rows of the two checks that the location mismatch analyzer replaced: [read] builds its first
 * checkpoint from them and [write] removes them.
 *
 * Store failures are passed on; the checkpointer counts them and tries again at the next save.
 *
 * @param analyzerIds the IDs of the loaded analyzers.
 */
internal class DaoCheckpointStore(
    private val dao: AnalyzerStateDao,
    analyzerIds: Collection<String>,
) : CheckpointStore {

    private val ids: List<String> = analyzerIds.distinct().sorted()

    override suspend fun write(records: List<CheckpointRecord>) {
        for (record in records) {
            val simId = simIdOf(record.simIndex)
            dao.upsert(
                AnalyzerStateRow(
                    analyzerId = record.analyzerId,
                    simId = simId,
                    analyzerVersion = record.analyzerVersion,
                    state = Blob.of(record.state),
                    lastSeq = record.lastSeq,
                    checkpointMs = record.checkpointMs,
                ),
            )
            // The saved state of the former checks is in this record now. Remove the old rows.
            if (record.analyzerId == LocationMismatchAnalyzer.ID) {
                for (former in FORMER_LOCATION_MISMATCH_IDS) dao.delete(former, simId)
            }
        }
    }

    override suspend fun read(simIndex: Int): List<CheckpointRecord> {
        val simId = simIdOf(simIndex)
        return ids.mapNotNull { id ->
            val row = dao.get(id, simId)
            when {
                row != null -> recordOf(row, simIndex)
                id == LocationMismatchAnalyzer.ID -> formerLocationMismatch(simIndex, simId)
                else -> null
            }
        }
    }

    private fun recordOf(row: AnalyzerStateRow, simIndex: Int) = CheckpointRecord(
        analyzerId = row.analyzerId,
        simIndex = simIndex,
        analyzerVersion = row.analyzerVersion,
        state = row.state.toByteArray(),
        lastSeq = row.lastSeq,
        checkpointMs = row.checkpointMs,
    )

    /**
     * The checkpoint of the location mismatch analyzer from the rows of the two checks that it
     * replaced, so that the learned tower places and the open position state stay after the update.
     * The earlier sequence number is used, so that neither check misses an event. Null when the
     * lane has no row of either check.
     */
    private suspend fun formerLocationMismatch(simIndex: Int, simId: Long): CheckpointRecord? {
        val tower = dao.get(LocationMismatchAnalyzer.FORMER_TOWER_ID, simId)
        val position = dao.get(LocationMismatchAnalyzer.FORMER_POSITION_ID, simId)
        val rows = listOfNotNull(tower, position)
        if (rows.isEmpty()) return null
        return CheckpointRecord(
            analyzerId = LocationMismatchAnalyzer.ID,
            simIndex = simIndex,
            analyzerVersion = LocationMismatchAnalyzer.VERSION,
            state = LocationMismatchAnalyzer.stateFromFormer(tower?.state?.toByteArray(), position?.state?.toByteArray()),
            // The earlier sequence number, so that neither check misses an event. A row with no
            // sequence number means that the replay point is not known.
            lastSeq = rows.map { it.lastSeq }.let { seqs -> if (null in seqs) null else seqs.filterNotNull().min() },
            checkpointMs = rows.maxOf { it.checkpointMs },
        )
    }

    override suspend fun delete(analyzerId: String, simIndex: Int) {
        dao.delete(analyzerId, simIdOf(simIndex))
    }

    companion object {
        /** The table key of lane [simIndex]: the device lane maps to the all-SIMs value. */
        fun simIdOf(simIndex: Int): Long = if (simIndex == SimSlot.DEVICE.index) ALL_SIMS else simIndex.toLong()

        private val FORMER_LOCATION_MISMATCH_IDS: List<String> =
            listOf(LocationMismatchAnalyzer.FORMER_TOWER_ID, LocationMismatchAnalyzer.FORMER_POSITION_ID)
    }
}
