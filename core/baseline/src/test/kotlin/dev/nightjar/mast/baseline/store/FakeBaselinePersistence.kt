package dev.nightjar.mast.baseline.store

import kotlinx.coroutines.CompletableDeferred
import java.io.IOException

/**
 * An in-memory store with the same key rule as the `baselines` table: one row per (SIM, network,
 * metric, area, bin). Each call can be set to fail, to test store failures.
 */
internal class FakeBaselinePersistence : BaselinePersistence {
    private data class RowKey(
        val iccidHash: String,
        val plmn: String,
        val metric: String,
        val areaKey: String,
        val bin: Int,
    )

    private val rows = LinkedHashMap<RowKey, StoredBin>()

    var failUpserts = 0
    var failLoads = 0
    var failDeletes = 0
    var failLastUpdates = 0
    var upsertCalls = 0

    /** When set, each write waits for it, to hold a save inside the store call. */
    var upsertGate: CompletableDeferred<Unit>? = null
    var loadCalls = 0

    /** Every batch that was written, in order. */
    val batches = ArrayList<List<StoredBin>>()

    val all: List<StoredBin> get() = rows.values.toList()

    fun rowsOf(iccidHash: String): List<StoredBin> = rows.values.filter { it.iccidHash == iccidHash }

    /** Writes a row as it is, without checks, to model a damaged or foreign row. */
    fun putRaw(row: StoredBin) {
        rows[keyOf(row)] = row
    }

    /** SIMs that have no SIM row: their bins are not written, as the app table does. */
    val simsWithoutRow = HashSet<String>()

    /** Point reads made through [loadBins], one per asked address. */
    var pointReads = 0
    var loadBinsCalls = 0

    /** The number of bins passed to each write, in order, written or not. */
    val upsertSizes = ArrayList<Int>()

    override suspend fun upsert(bins: List<StoredBin>) {
        upsertCalls++
        upsertSizes.add(bins.size)
        upsertGate?.await()
        if (failUpserts > 0) {
            failUpserts--
            throw IOException("disk full")
        }
        val (missing, written) = bins.partition { it.iccidHash in simsWithoutRow }
        written.forEach { rows[keyOf(it)] = it }
        if (written.isNotEmpty()) batches.add(written)
        if (missing.isNotEmpty()) throw MissingSimRowsException(missing.mapTo(LinkedHashSet()) { it.iccidHash })
    }

    override suspend fun load(iccidHash: String): List<StoredBin> {
        loadCalls++
        if (failLoads > 0) {
            failLoads--
            throw IOException("database locked")
        }
        return rowsOf(iccidHash)
    }

    /** A read like [load]: [failLoads] makes it fail too. */
    override suspend fun loadBins(iccidHash: String, refs: Collection<StoredBinRef>): List<StoredBin> {
        loadBinsCalls++
        if (failLoads > 0) {
            failLoads--
            throw IOException("database locked")
        }
        return refs.toSet().mapNotNull { ref ->
            pointReads++
            rows[RowKey(iccidHash, ref.plmn, ref.metric, ref.areaKey, ref.bin)]
        }
    }

    override suspend fun deleteSim(iccidHash: String): Int {
        if (failDeletes > 0) {
            failDeletes--
            throw IOException("database locked")
        }
        val doomed = rows.keys.filter { it.iccidHash == iccidHash }
        doomed.forEach { rows.remove(it) }
        return doomed.size
    }

    override suspend fun lastUpdates(): Map<String, Long> {
        if (failLastUpdates > 0) {
            failLastUpdates--
            throw IOException("database locked")
        }
        val out = HashMap<String, Long>()
        for (row in rows.values) out[row.iccidHash] = maxOf(out[row.iccidHash] ?: Long.MIN_VALUE, row.updatedMs)
        return out
    }

    private fun keyOf(row: StoredBin) = RowKey(row.iccidHash, row.plmn, row.metric, row.areaKey, row.bin)
}
