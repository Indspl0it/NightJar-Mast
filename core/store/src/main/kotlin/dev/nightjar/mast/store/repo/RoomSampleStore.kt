package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.Blob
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

    override suspend fun changeSamples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
        if (fromMs > toMs || sim.isDevice) return emptyList()
        val simId = sims.simIdForSlot(sim, toMs) ?: return emptyList()
        return samples.changeSamples(simId, fromMs, exclusiveEnd(toMs))
            .filter { it.tsMs <= toMs }
            .mapNotNull { it.toSample(sim) }
    }

    override suspend fun lastSampleBefore(sim: SimSlot, beforeMs: Long, lookBackMs: Long): CellSample? {
        if (sim.isDevice || beforeMs <= 0L || lookBackMs <= 0L) return null
        val simId = sims.simIdForSlot(sim, beforeMs - 1) ?: return null
        val start = (beforeMs - lookBackMs).coerceAtLeast(0L)
        // One row from the index on SIM and time, whatever the number of samples in the look-back.
        return samples.lastSampleBefore(simId, beforeMs)?.takeIf { it.tsMs >= start }?.toSample(sim)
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

    /**
     * Removes the samples older than [cutoffMs], one SIM at a time. The only index of the table
     * starts with the SIM, so `ts_ms < ?` alone would scan every row of the table inside the write
     * transaction; with the SIM in the condition each delete is a range on the index.
     */
    override suspend fun purgeBefore(cutoffMs: Long): Int = db.withTransaction {
        val simIds = ArrayList<Long>()
        db.query(SimpleSQLiteQuery(SIM_IDS_SQL)).use { cursor ->
            while (cursor.moveToNext()) simIds += cursor.getLong(0)
        }
        var removed = 0
        for (simId in simIds) {
            db.openHelper.writableDatabase.compileStatement(PURGE_SQL).use { statement ->
                statement.bindLong(1, simId)
                statement.bindLong(2, cutoffMs)
                removed += statement.executeUpdateDelete()
            }
        }
        removed
    }

    /**
     * The advertised list comes from the newest `sib_neighbour_lists` row of the cell (any SIM: the
     * list belongs to the cell). The reported count is the largest neighbour count of the
     * `neighbour_reports` rows of [sim] in the range that name the cell as serving cell. A row that
     * is not a version 1 blob counts as no data.
     */
    override suspend fun neighbourEvidence(
        sim: SimSlot,
        servingCellKey: String,
        fromMs: Long,
        toMs: Long,
    ): NeighbourEvidence {
        val advertised = samples.latestSibList(servingCellKey)?.let { advertisedCountOf(it.advertised) }
        val reported = if (fromMs > toMs || sim.isDevice) {
            null
        } else {
            val simId = sims.simIdForSlot(sim, toMs)
            if (simId == null) {
                null
            } else {
                samples.neighbourReports(simId, fromMs, toMs)
                    .filter { it.servingCellKey == servingCellKey }
                    .mapNotNull { reportCountOf(it.neighbours) }
                    .maxOrNull()
            }
        }
        return NeighbourEvidence(advertisedCount = advertised, reportedCount = reported)
    }

    @Synchronized
    private fun countSkipped(count: Int) {
        if (count > 0) skipped = saturatingAdd(skipped, count.toLong())
    }

    internal companion object {
        const val PURGE_SQL: String = "DELETE FROM cell_samples WHERE sim_id = ? AND ts_ms < ?"

        private const val SIM_IDS_SQL: String = "SELECT id FROM sims ORDER BY id"

        private const val NR: String = "nr"
        private const val NR_STATE_NSA: String = "nsa"

        private const val BLOB_VERSION: Int = 1
        private const val MAX_U16: Int = 0xFFFF

        /**
         * The neighbour count of an advertised list blob: `u8 version, u8 net type, u16 count, ...`, all
         * big-endian (the packing of the neighbour sampler). An empty blob is a list of 0 neighbours. Null
         * when the blob is not a version 1 list.
         */
        fun advertisedCountOf(blob: Blob): Int? {
            val bytes = blob.toByteArray()
            if (bytes.isEmpty()) return 0
            if (bytes.size < ADVERTISED_HEADER || (bytes[0].toInt() and 0xFF) != BLOB_VERSION) return null
            return ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        }

        /**
         * The neighbour count of a measurement report blob: `u8 version, u16 count, ...`, big-endian.
         * Null when the blob is not a version 1 report.
         */
        fun reportCountOf(blob: Blob): Int? {
            val bytes = blob.toByteArray()
            if (bytes.size < REPORT_HEADER || (bytes[0].toInt() and 0xFF) != BLOB_VERSION) return null
            return (((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)).coerceAtMost(MAX_U16)
        }

        private const val ADVERTISED_HEADER: Int = 4
        private const val REPORT_HEADER: Int = 3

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
