package dev.nightjar.mast.app.wiring.recorder

import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.api.SimRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf

/** Samples, rollups and spans in memory. Only the calls of the recorder adapters are real. */
internal class MemorySampleDao : SampleDao {
    val samples = mutableListOf<CellSampleRow>()
    val rollups = mutableListOf<CellSampleRollupRow>()
    val spans = mutableListOf<NetTypeSpanRow>()

    override suspend fun insertSamples(rows: List<CellSampleRow>): List<Long> {
        samples += rows
        return rows.map { 1L }
    }

    override suspend fun samples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> =
        samples.filter { it.simId == simId && it.tsMs >= fromMs && it.tsMs < toMs }

    override suspend fun upsertRollups(rows: List<CellSampleRollupRow>) {
        for (row in rows) {
            rollups.removeAll { it.simId == row.simId && it.minuteMs == row.minuteMs }
            rollups += row
        }
    }

    override suspend fun rollups(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRollupRow> =
        rollups.filter { it.simId == simId && it.minuteMs >= fromMs && it.minuteMs < toMs }

    override suspend fun insertNeighbourReports(rows: List<NeighbourReportRow>): List<Long> = rows.map { 1L }

    override suspend fun neighbourReports(simId: Long, fromMs: Long, toMs: Long): List<NeighbourReportRow> =
        emptyList()

    override suspend fun insertSibLists(rows: List<SibNeighbourListRow>): List<Long> = rows.map { 1L }

    override suspend fun latestSibList(servingCellKey: String): SibNeighbourListRow? = null

    override suspend fun insertSpan(row: NetTypeSpanRow): Long {
        val id = spans.size.toLong() + 1
        spans += row.copy(id = id)
        return id
    }

    override suspend fun closeSpan(id: Long, endMs: Long): Boolean {
        val index = spans.indexOfFirst { it.id == id && it.endMs == null }
        if (index < 0) return false
        spans[index] = spans[index].copy(endMs = endMs)
        return true
    }

    override suspend fun openSpan(simId: Long): NetTypeSpanRow? =
        spans.lastOrNull { it.simId == simId && it.endMs == null }

    override suspend fun spans(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
        spans.filter { it.simId == simId }
}

/** The `sims` rows and the meta values in memory. The event calls are not used. */
internal class MemoryEventDao : EventDao {
    val sims = MutableStateFlow<List<SimRow>>(emptyList())
    val meta = mutableMapOf<String, String>()

    override suspend fun upsertSim(sim: SimRow): Long {
        sims.value = sims.value + sim
        return sim.id
    }

    override suspend fun sim(id: Long): SimRow? = sims.value.firstOrNull { it.id == id }

    override suspend fun simByIccidHash(iccidHash: String): SimRow? =
        sims.value.firstOrNull { it.iccidHash == iccidHash }

    override fun observeSims(): Flow<List<SimRow>> = sims

    override suspend fun simIdForSlot(slot: SimSlot, atMs: Long): Long? =
        sims.value.lastOrNull { it.slot == slot.index }?.id

    override suspend fun slotForSimId(id: Long): SimSlot? = sim(id)?.slot?.let { SimSlot(it) }

    override suspend fun putMeta(key: String, value: String) {
        meta[key] = value
    }

    override suspend fun meta(key: String): String? = meta[key]

    override suspend fun insertEvents(rows: List<EventRow>): List<Long> = rows.map { 1L }

    override suspend fun event(id: Long): EventRow? = null

    override suspend fun eventsByIds(ids: Collection<Long>): List<EventRow> = emptyList()

    override suspend fun eventsBetween(
        fromMs: Long,
        toMs: Long,
        simId: Long?,
        types: Set<Int>?,
        limit: Int,
    ): List<EventRow> = emptyList()

    override suspend fun eventsForCell(cellKey: String, fromMs: Long, toMs: Long): List<EventRow> = emptyList()

    override suspend fun lastSeq(bootId: String, source: Int): Long? = null

    override fun observeLatest(limit: Int): Flow<List<EventRow>> = flowOf(emptyList())
}
