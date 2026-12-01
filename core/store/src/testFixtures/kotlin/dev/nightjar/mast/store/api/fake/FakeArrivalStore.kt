package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore

/** In-memory [ArrivalStore]. A range is half open and rows come back oldest first, then in insertion order. */
class FakeArrivalStore : ArrivalStore {
    private val rows = ArrayList<ArrivalRecord>()

    override suspend fun add(record: ArrivalRecord) {
        synchronized(rows) { rows += record }
    }

    override suspend fun between(fromMs: Long, toMs: Long): List<ArrivalRecord> =
        synchronized(rows) { rows.filter { it.atMs >= fromMs && it.atMs < toMs }.sortedBy { it.atMs } }
}
