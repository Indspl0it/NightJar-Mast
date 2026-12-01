package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.db.NightJarDatabase
import nightjar.contract.v1.NetType
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The radio samples over the `cell_samples` table of the encrypted store.
 *
 * SIMs: the `sim_id` column points at the `sims` row of the SIM in the slot at the sample time,
 * as the recorder writers do. A sample of a slot with no `sims` row, or with a network
 * type that has no key, cannot be stored and is left out; [skippedCount] counts them. A query
 * reads the SIM that holds the slot at the end of the range.
 *
 * Network types: the table holds the cell key network names. "nr" comes back as non-standalone 5G
 * when the stored NR state is "nsa", and as standalone 5G otherwise.
 *
 * Ordering: lists are oldest first, then in insertion order. Ranges are inclusive at both ends.
 *
 * [rollups] is computed from the stored samples, with the rules of the in-memory fake: buckets
 * aligned to the epoch, the time on a network type runs from a sample to the next sample in the
 * range and is cut at the end of the bucket, the last sample counts 0 ms, an empty bucket is left
 * out, and the median of an even count is the mean of the two middle values.
 */
@Singleton
class RoomSampleStore internal constructor(
    private val db: NightJarDatabase,
    private val samples: SampleDao,
    private val sims: EventDao,
) : SampleStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.sampleDao(), db.eventDao())

    @Volatile
    private var skipped: Long = 0L

    /** Samples left out since start, because their SIM or network type cannot be stored. */
    val skippedCount: Long get() = skipped

    override suspend fun appendSamples(samples: List<CellSample>) {
        if (samples.isEmpty()) return
        db.withTransaction {
            val rows = samples.mapNotNull { sample ->
                val netType = CellKeys.netTypeKey(sample.netType)
                val simId = sims.simIdForSlot(sample.sim, sample.tsMs)
                if (netType == null || simId == null) null else sample.toRow(simId, netType)
            }
            countSkipped(samples.size - rows.size)
            if (rows.isNotEmpty()) this.samples.insertSamples(rows)
        }
    }

    override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
        if (fromMs > toMs || sim.isDevice) return emptyList()
        val simId = sims.simIdForSlot(sim, toMs) ?: return emptyList()
        return samples.samples(simId, fromMs, exclusiveEnd(toMs))
            .filter { it.tsMs <= toMs }
            .mapNotNull { it.toSample(sim) }
    }

    override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> {
        require(bucketMs > 0) { "A bucket must be longer than 0 ms: $bucketMs" }
        return rollupsOf(sim, samples(sim, fromMs, toMs), bucketMs)
    }

    override suspend fun firstSightings(sim: SimSlot, fromMs: Long, toMs: Long, limit: Int): List<CellSample> {
        if (fromMs > toMs || sim.isDevice || limit <= 0) return emptyList()
        val simId = sims.simIdForSlot(sim, toMs) ?: return emptyList()
        return samples.firstSamplesByCell(simId, fromMs, exclusiveEnd(toMs), limit)
            .filter { it.tsMs <= toMs }
            .mapNotNull { it.toSample(sim) }
    }

    override suspend fun activeBuckets(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
        require(bucketMs > 0) { "A bucket must be longer than 0 ms: $bucketMs" }
        if (toMs <= fromMs || sim.isDevice) return emptyList()
        val simId = sims.simIdForSlot(sim, toMs) ?: return emptyList()
        return samples.activeBuckets(simId, fromMs, toMs, bucketMs)
    }

    override suspend fun purgeBefore(cutoffMs: Long): Int = db.withTransaction {
        var removed = 0
        for (sql in PURGE_SQL) {
            db.openHelper.writableDatabase.compileStatement(sql).use { statement ->
                statement.bindLong(1, cutoffMs)
                removed += statement.executeUpdateDelete()
            }
        }
        removed
    }

    @Synchronized
    private fun countSkipped(count: Int) {
        if (count > 0) skipped = saturatingAdd(skipped, count.toLong())
    }

    internal companion object {
        val PURGE_SQL: List<String> = listOf(
            "DELETE FROM cell_samples WHERE ts_ms < ?",
        )

        private const val NR: String = "nr"
        private const val NR_STATE_NSA: String = "nsa"

        /** The exclusive end that covers [toMs]. A range up to the largest time ends there. */
        fun exclusiveEnd(toMs: Long): Long = if (toMs == Long.MAX_VALUE) Long.MAX_VALUE else toMs + 1

        fun CellSample.toRow(simId: Long, netTypeKey: String): CellSampleRow = CellSampleRow(
            tsMs = tsMs,
            simId = simId,
            netType = netTypeKey,
            band = band,
            arfcn = arfcn,
            pci = pci,
            cellKey = cellKey,
            tac = tac,
            rsrp = rsrp,
            rsrq = rsrq,
            sinr = sinr,
            ta = ta,
            nrState = nrState,
            screenOn = screenOn,
        )

        /** The sample of this row, or null when the network type is unknown or a value breaks a sample rule. */
        fun CellSampleRow.toSample(sim: SimSlot): CellSample? {
            val type = netTypeOf(netType, nrState) ?: return null
            return try {
                CellSample(
                    tsMs = tsMs,
                    sim = sim,
                    netType = type,
                    band = band,
                    arfcn = arfcn,
                    pci = pci,
                    cellKey = cellKey,
                    tac = tac,
                    rsrp = rsrp,
                    rsrq = rsrq,
                    sinr = sinr,
                    ta = ta,
                    nrState = nrState,
                    screenOn = screenOn,
                )
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** The network type of a stored network name, using the NR state to tell the two 5G modes apart. */
        fun netTypeOf(key: String, nrState: String?): NetType? {
            if (key == NR) return if (nrState == NR_STATE_NSA) NetType.NET_TYPE_NR_NSA else NetType.NET_TYPE_NR_SA
            return NetType.entries.firstOrNull { it != NetType.NET_TYPE_NR_NSA && CellKeys.netTypeKey(it) == key }
        }

        /** The rollup key of [netType]: the lower-case value name without its prefix, for example `lte`. */
        fun rollupKey(netType: NetType): String = netType.name.removePrefix("NET_TYPE_").lowercase()

        /** The rollups of [inRange], which holds the samples of [sim] in the range, oldest first. */
        fun rollupsOf(sim: SimSlot, inRange: List<CellSample>, bucketMs: Long): List<SampleRollup> {
            if (inRange.isEmpty()) return emptyList()
            val byBucket = LinkedHashMap<Long, MutableList<Pair<CellSample, Long>>>()
            inRange.forEachIndexed { index, sample ->
                val bucketStart = saturatingMultiply(Math.floorDiv(sample.tsMs, bucketMs), bucketMs)
                val bucketEnd = saturatingAdd(bucketStart, bucketMs)
                val next = inRange.getOrNull(index + 1)?.tsMs
                val durationMs = if (next == null) 0L else saturatingSubtract(minOf(next, bucketEnd), sample.tsMs)
                byBucket.getOrPut(bucketStart) { mutableListOf() }.add(sample to durationMs)
            }
            return byBucket.map { (start, entries) ->
                val ms = LinkedHashMap<String, Long>()
                for ((sample, durationMs) in entries) {
                    val key = rollupKey(sample.netType)
                    ms[key] = saturatingAdd(ms[key] ?: 0L, durationMs)
                }
                SampleRollup(
                    sim = sim,
                    bucketStartMs = start,
                    samples = entries.size,
                    msByNetType = ms,
                    medianRsrp = median(entries.mapNotNull { it.first.rsrp }),
                )
            }
        }

        private fun median(values: List<Double>): Double? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
        }
    }
}
