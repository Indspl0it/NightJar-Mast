package dev.nightjar.mast.baseline.store

import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

/**
 * An in-memory `baseline_held` table: one row for each ID. Each call can be set to fail, and a
 * write can be held inside the call to test changes that come while a save runs.
 */
internal class FakeHeldPersistence : HeldSamplePersistence {
    val rows = LinkedHashMap<Long, HeldRow>()
    var failApplies = 0
    var failLoads = 0
    var applyCalls = 0
    var loadCalls = 0

    /** When set, each write waits for it before it commits, to hold a save inside the store call. */
    var applyGate: CompletableDeferred<Unit>? = null

    /** Completes when a write is waiting at [applyGate]. */
    var applyEntered: CompletableDeferred<Unit>? = null

    /** Every write, in order, as (deleted IDs, written IDs). */
    val writes = ArrayList<Pair<List<Long>, List<Long>>>()

    val sorted: List<HeldRow> get() = rows.values.sortedBy { it.id }

    override suspend fun apply(deleteIds: Collection<Long>, upserts: List<HeldRow>) {
        applyCalls++
        applyEntered?.complete(Unit)
        applyGate?.await()
        if (failApplies > 0) {
            failApplies--
            throw IOException("apply")
        }
        writes += deleteIds.toList() to upserts.map { it.id }
        for (id in deleteIds) rows.remove(id)
        for (row in upserts) rows[row.id] = row
    }

    override suspend fun loadAll(): List<HeldRow> {
        loadCalls++
        if (failLoads > 0) {
            failLoads--
            throw IOException("load")
        }
        return sorted
    }
}
