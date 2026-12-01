package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.store.BaselinePersistence
import dev.nightjar.mast.baseline.store.MissingSimRowsException
import dev.nightjar.mast.baseline.store.StoredBin
import dev.nightjar.mast.baseline.store.StoredBinRef
import dev.nightjar.mast.store.api.BaselineBinDao
import dev.nightjar.mast.store.api.BaselineDao
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob

/**
 * Saves the baseline bins in the `baselines` table of the store.
 *
 * The engine names a SIM by its ICCID hash; the table names it by its `sims` row ID. A bin of a
 * SIM that has no `sims` row yet cannot be written: the bins of the SIMs that have a row are
 * written in one transaction, then [MissingSimRowsException] names the SIMs with no row. The store
 * keeps only those bins waiting, so one missing SIM row never makes a save write the whole batch
 * again. A SIM with no row has no saved bins and nothing to delete.
 *
 * @param binDao The per-SIM queries: SIM row lookup, batch write, per-SIM read and delete.
 * @param rowDao The row-key read, used for the point reads of [loadBins].
 */
class DaoBaselinePersistence(
    private val binDao: BaselineBinDao,
    private val rowDao: BaselineDao,
) : BaselinePersistence {
    override suspend fun upsert(bins: List<StoredBin>) {
        if (bins.isEmpty()) return
        val ids = HashMap<String, Long?>()
        val rows = ArrayList<BaselineRow>(bins.size)
        val missing = LinkedHashSet<String>()
        for (bin in bins) {
            val simId = ids.getOrPut(bin.iccidHash) { binDao.simIdForHash(bin.iccidHash) }
            if (simId == null) {
                missing += bin.iccidHash
                continue
            }
            rows += BaselineRow(
                simId = simId,
                plmn = bin.plmn,
                metric = bin.metric,
                areaKey = bin.areaKey,
                bin = bin.bin,
                stats = Blob.of(bin.stats),
                learningState = bin.learningState,
                learningDays = bin.learningDays,
                updatedMs = bin.updatedMs,
            )
        }
        if (rows.isNotEmpty()) binDao.upsertAll(rows)
        if (missing.isNotEmpty()) throw MissingSimRowsException(missing)
    }

    override suspend fun load(iccidHash: String): List<StoredBin> {
        val simId = binDao.simIdForHash(iccidHash) ?: return emptyList()
        return binDao.forSimAllNetworks(simId).map { it.toStored(iccidHash) }
    }

    /** Point reads by row key: one indexed read per address, never the whole SIM. */
    override suspend fun loadBins(iccidHash: String, refs: Collection<StoredBinRef>): List<StoredBin> {
        if (refs.isEmpty()) return emptyList()
        val simId = binDao.simIdForHash(iccidHash) ?: return emptyList()
        return refs.toSet().mapNotNull { ref ->
            rowDao.get(simId, ref.plmn, ref.metric, ref.areaKey, ref.bin)?.toStored(iccidHash)
        }
    }

    override suspend fun deleteSim(iccidHash: String): Int {
        val simId = binDao.simIdForHash(iccidHash) ?: return 0
        return binDao.deleteForSim(simId)
    }

    override suspend fun lastUpdates(): Map<String, Long> =
        binDao.lastUpdates().groupBy { it.iccidHash }.mapValues { (_, list) -> list.maxOf { it.updatedMs } }

    private fun BaselineRow.toStored(iccidHash: String): StoredBin = StoredBin(
        iccidHash = iccidHash,
        plmn = plmn,
        metric = metric,
        areaKey = areaKey,
        bin = bin,
        stats = stats.toByteArray(),
        learningState = learningState,
        learningDays = learningDays,
        updatedMs = updatedMs,
    )
}
