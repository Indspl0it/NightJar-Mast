package dev.nightjar.mast.app.wiring.recorder3

import dev.nightjar.mast.recorder.slice.SliceRow
import dev.nightjar.mast.recorder.slice.SliceStore
import dev.nightjar.mast.store.api.RawDao
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.RawSliceState
import kotlinx.coroutines.flow.first

/**
 * The slice writer's store port over the raw_slices table.
 *
 * - The writer's keys and the table keys are the same text ("qmdl", "writing", ...). A row that the
 *   table holds with another state is never reported as writing or complete.
 * - [writing] reads all slices once. Retention caps the slices, so the list stays small.
 *
 * @param raw The raw table DAO.
 */
class StoreSliceStore(private val raw: RawDao) : SliceStore {

    override suspend fun insert(row: SliceRow): Long = raw.insertSlice(storeRowOf(row.copy(id = 0L)))

    override suspend fun update(row: SliceRow): Boolean {
        if (row.id <= 0L) return false
        return raw.updateSlice(storeRowOf(row))
    }

    override suspend fun unpinnedBytes(): Long = raw.unpinnedSliceBytes().coerceAtLeast(0L)

    override suspend fun writing(): List<SliceRow> =
        raw.observeSlices().first().filter { it.state == RawSliceState.WRITING }.map { sliceRowOf(it) }

    override suspend fun hasCompleteSlice(incidentId: Long): Boolean =
        raw.slicesForIncident(incidentId).any { it.state == RawSliceState.COMPLETE }

    companion object {
        /** The table row of [row]. */
        fun storeRowOf(row: SliceRow): RawSliceRow = RawSliceRow(
            id = row.id,
            kind = row.kind,
            fromMs = row.fromMs,
            toMs = row.toMs,
            fileName = row.fileName,
            sizeBytes = row.sizeBytes,
            sha256 = row.sha256,
            incidentId = row.incidentId,
            reason = row.reason,
            state = row.state,
            createdMs = row.createdMs,
        )

        /** The writer row of [row]. */
        fun sliceRowOf(row: RawSliceRow): SliceRow = SliceRow(
            id = row.id,
            kind = row.kind,
            fromMs = row.fromMs,
            toMs = row.toMs,
            fileName = row.fileName,
            sizeBytes = row.sizeBytes,
            sha256 = row.sha256,
            incidentId = row.incidentId,
            reason = row.reason,
            state = row.state,
            createdMs = row.createdMs,
        )
    }
}
