package dev.nightjar.mast.store.writer

import androidx.room.withTransaction
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.db.NightJarDatabase

/**
 * Writes one batch of queued rows in one database transaction.
 *
 * Rules:
 * - All rows of the batch commit, or none do. A failure throws and leaves the database unchanged.
 * - The rows of one table are written in the order of the batch.
 * - An empty batch writes nothing and does not open a transaction.
 */
fun interface BatchCommitter {
    suspend fun commit(batch: List<QueuedRow>)
}

/** [BatchCommitter] for the store database. Each batch is one Room transaction. */
class RoomBatchCommitter(private val db: NightJarDatabase) : BatchCommitter {

    override suspend fun commit(batch: List<QueuedRow>) {
        if (batch.isEmpty()) return
        val groups = RowGroups.of(batch)
        db.withTransaction {
            if (groups.events.isNotEmpty()) db.eventDao().insertEvents(groups.events)
            if (groups.frames.isNotEmpty()) db.rawDao().insertFrames(groups.frames)
            if (groups.fixes.isNotEmpty()) db.locationDao().insertFixes(groups.fixes)
            if (groups.neighbours.isNotEmpty()) db.sampleDao().insertNeighbourReports(groups.neighbours)
            if (groups.sibLists.isNotEmpty()) db.sampleDao().insertSibLists(groups.sibLists)
            if (groups.samples.isNotEmpty()) db.sampleDao().insertSamples(groups.samples)
            if (groups.sightings.isNotEmpty()) db.cellDao().insertSightings(groups.sightings)
            if (groups.rates.isNotEmpty()) db.modemHealthDao().upsertRates(groups.rates)
        }
    }
}

/** The rows of one batch, split by table, each list in batch order. */
internal class RowGroups private constructor() {
    val events = ArrayList<EventRow>()
    val frames = ArrayList<RawFrameRow>()
    val fixes = ArrayList<LocationFixRow>()
    val neighbours = ArrayList<NeighbourReportRow>()
    val sibLists = ArrayList<SibNeighbourListRow>()
    val samples = ArrayList<CellSampleRow>()
    val sightings = ArrayList<CellSightingRow>()
    val rates = ArrayList<ModemRateRow>()

    companion object {
        fun of(batch: List<QueuedRow>): RowGroups {
            val groups = RowGroups()
            for (queued in batch) {
                when (queued) {
                    is QueuedRow.Event -> groups.events += queued.row
                    is QueuedRow.RawFrame -> groups.frames += queued.row
                    is QueuedRow.Location -> groups.fixes += queued.row
                    is QueuedRow.Neighbours -> groups.neighbours += queued.row
                    is QueuedRow.SibNeighbours -> groups.sibLists += queued.row
                    is QueuedRow.Sample -> groups.samples += queued.row
                    is QueuedRow.Sighting -> groups.sightings += queued.row
                    is QueuedRow.ModemRate -> groups.rates += queued.row
                }
            }
            return groups
        }
    }
}
