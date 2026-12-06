package dev.nightjar.mast.core.api.fakes.store

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.model.entity.CellRole
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.store.AnalyzerCheckpoint
import dev.nightjar.mast.core.api.store.AnalyzerStateStore
import dev.nightjar.mast.core.api.store.BaselineStore
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.GeoBox
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.NeighbourEvidence
import dev.nightjar.mast.core.api.store.SampleRollup
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.NetType

/** Newest first: by start time, then by ID. */
private val NEWEST_INCIDENT_FIRST: Comparator<Incident> =
    compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value }

/**
 * An in-memory [IncidentStore]. It is thread-safe.
 *
 * - IDs start at 1. An incident with ID 0 gets the next free ID. An incident with another ID is
 *   inserted or replaced under that ID, and later new IDs are above it.
 * - Lists are newest first: by start wall-clock time, then by ID. Ranges are inclusive.
 * - [addFindings] skips a finding that the incident already holds (equal value).
 * - [observeOpen] emits the current open list at once and then after each change.
 */
public class FakeIncidentStore : IncidentStore {
    private val lock = Any()
    private val incidents = LinkedHashMap<Long, Incident>()
    private var nextId = 1L
    private val openFlow = MutableStateFlow<List<Incident>>(emptyList())

    /** Every stored incident, newest first, without a store call. */
    public val all: List<Incident>
        get() = synchronized(lock) { incidents.values.sortedWith(NEWEST_INCIDENT_FIRST) }

    override suspend fun upsert(incident: Incident): IncidentId = synchronized(lock) {
        require(incident.id.value >= 0) { "An incident ID cannot be negative: ${incident.id.value}" }
        val stored = if (incident.id.value == 0L) incident.copy(id = IncidentId(nextId)) else incident
        incidents[stored.id.value] = stored
        if (stored.id.value >= nextId) nextId = stored.id.value + 1
        publishLocked()
        stored.id
    }

    override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
        synchronized(lock) {
            val current = incidents[id.value] ?: return
            val added = findings.distinct().filter { it !in current.signals }
            if (added.isEmpty()) return
            incidents[id.value] = current.copy(signals = current.signals + added)
            publishLocked()
        }
    }

    override suspend fun get(id: IncidentId): Incident? = synchronized(lock) { incidents[id.value] }

    override fun observeOpen(): Flow<List<Incident>> = openFlow.asStateFlow()

    override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        if (fromMs > toMs) return emptyList()
        return synchronized(lock) {
            incidents.values.filter { it.startEpochMs in fromMs..toMs }.sortedWith(NEWEST_INCIDENT_FIRST).take(limit)
        }
    }

    override suspend fun listAlertSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        if (fromMs > toMs) return emptyList()
        // The verdict filter runs before the limit, as in the real store.
        return synchronized(lock) {
            incidents.values
                .filter { it.startEpochMs in fromMs..toMs && it.verdict != Verdict.INFO }
                .sortedWith(NEWEST_INCIDENT_FIRST)
                .take(limit)
        }
    }

    override suspend fun markReviewed(id: IncidentId) {
        update(id) { it.copy(reviewed = true) }
    }

    override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
        update(id) { it.copy(userVerdict = verdict) }
    }

    private fun update(id: IncidentId, change: (Incident) -> Incident) {
        synchronized(lock) {
            val current = incidents[id.value] ?: return
            incidents[id.value] = change(current)
            publishLocked()
        }
    }

    private fun publishLocked() {
        openFlow.value = incidents.values.filter { it.open }.sortedWith(NEWEST_INCIDENT_FIRST)
    }
}

/**
 * An in-memory [CellStore]. It is thread-safe.
 *
 * - A sighting with the same cell key, role, SIM and time replaces the earlier one.
 * - Lists are newest first (by time). [history] ranges are inclusive.
 * - [queryBox] takes, for each cell, its newest sighting that has a position, and returns those in
 *   the box, newest first.
 */
public class FakeCellStore(private val zone: java.time.ZoneId = java.time.ZoneId.systemDefault()) : CellStore {
    private data class Key(val cellKey: String, val role: CellRole, val sim: SimSlot?, val tsMs: Long)

    private val lock = Any()
    private val sightings = LinkedHashMap<Key, CellSighting>()

    /** Every stored sighting, newest first, without a store call. */
    public val all: List<CellSighting>
        get() = synchronized(lock) { sightings.values.sortedByDescending { it.tsMs } }

    override suspend fun upsertSighting(sighting: CellSighting) {
        synchronized(lock) {
            sightings[Key(sighting.cellKey, sighting.role, sighting.sim, sighting.tsMs)] = sighting
        }
    }

    override suspend fun get(cellKey: String, limit: Int): List<CellSighting> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return synchronized(lock) {
            sightings.values.filter { it.cellKey == cellKey }.sortedByDescending { it.tsMs }.take(limit)
        }
    }

    override suspend fun queryBox(box: GeoBox, limit: Int): List<CellSighting> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return synchronized(lock) {
            sightings.values
                .filter { it.lat != null && it.lon != null }
                .groupBy { it.cellKey }
                .mapNotNull { (_, list) -> list.maxByOrNull { it.tsMs } }
                .filter { box.contains(checkNotNull(it.lat), checkNotNull(it.lon)) }
                .sortedByDescending { it.tsMs }
                .take(limit)
        }
    }

    override suspend fun history(cellKey: String, fromMs: Long, toMs: Long): List<CellSighting> {
        if (fromMs > toMs) return emptyList()
        return synchronized(lock) {
            sightings.values.filter { it.cellKey == cellKey && it.tsMs in fromMs..toMs }.sortedByDescending { it.tsMs }
        }
    }

    /** The distinct calendar days of the stored sightings of [cellKey] in the zone of the fake. */
    override suspend fun seenDays(cellKey: String): Int = synchronized(lock) {
        sightings.values.filter { it.cellKey == cellKey }
            .map { java.time.Instant.ofEpochMilli(it.tsMs.coerceAtLeast(0L)).atZone(zone).toLocalDate() }
            .toSet()
            .size
    }
}

/**
 * An in-memory [SampleStore]. It is thread-safe.
 *
 * - Lists are oldest first, ranges inclusive. Samples with the same time keep insertion order.
 * - [rollups] uses buckets aligned to the epoch: a bucket starts at a multiple of `bucketMs`.
 *   The time on a network type is the time from a sample to the next sample of the same SIM in
 *   the range, cut at the end of the sample's bucket. The last sample in the range counts 0 ms.
 *   A bucket without samples is left out. The median of an even count is the mean of the two
 *   middle values.
 */
public class FakeSampleStore : SampleStore {
    private val lock = Any()
    private val samples = ArrayList<CellSample>()

    override suspend fun appendSamples(samples: List<CellSample>) {
        synchronized(lock) { this.samples.addAll(samples) }
    }

    override suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
        if (fromMs > toMs) return emptyList()
        return synchronized(lock) { samples.filter { it.sim == sim && it.tsMs in fromMs..toMs }.sortedBy { it.tsMs } }
    }

    override suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup> {
        require(bucketMs > 0) { "A bucket must be longer than 0 ms: $bucketMs" }
        val inRange = samples(sim, fromMs, toMs)
        if (inRange.isEmpty()) return emptyList()
        val byBucket = LinkedHashMap<Long, MutableList<Pair<CellSample, Long>>>()
        inRange.forEachIndexed { i, sample ->
            val bucketStart = Math.floorDiv(sample.tsMs, bucketMs) * bucketMs
            val bucketEnd = if (bucketStart > Long.MAX_VALUE - bucketMs) Long.MAX_VALUE else bucketStart + bucketMs
            val next = inRange.getOrNull(i + 1)?.tsMs
            val durationMs = if (next == null) 0L else minOf(next, bucketEnd) - sample.tsMs
            byBucket.getOrPut(bucketStart) { mutableListOf() }.add(sample to durationMs)
        }
        return byBucket.map { (start, entries) ->
            val ms = LinkedHashMap<String, Long>()
            for ((sample, durationMs) in entries) {
                val key = netTypeKey(sample.netType)
                ms[key] = (ms[key] ?: 0L) + durationMs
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

    override suspend fun purgeBefore(cutoffMs: Long): Int = synchronized(lock) {
        val before = samples.size
        samples.removeAll { it.tsMs < cutoffMs }
        before - samples.size
    }

    private val neighbours = HashMap<String, NeighbourEvidence>()

    /** Sets what [neighbourEvidence] answers for the serving cell [servingCellKey]. */
    public fun putNeighbourEvidence(servingCellKey: String, evidence: NeighbourEvidence) {
        synchronized(lock) { neighbours[servingCellKey] = evidence }
    }

    override suspend fun neighbourEvidence(
        sim: SimSlot,
        servingCellKey: String,
        fromMs: Long,
        toMs: Long,
    ): NeighbourEvidence = synchronized(lock) { neighbours[servingCellKey] } ?: NeighbourEvidence.UNKNOWN

    private fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    public companion object {
        /** The rollup key of [netType]: the lower-case value name without its prefix, for example `lte`. */
        public fun netTypeKey(netType: NetType): String = netType.name.removePrefix("NET_TYPE_").lowercase()
    }
}

/**
 * An in-memory [BaselineStore]. It is thread-safe.
 *
 * The fake cannot see which SIM card a baseline came from, so a test links a keyed ICCID hash to a
 * SIM slot with [linkIccidHash]. [resetForIccidHash] removes every baseline of the linked slot. An
 * unknown hash removes nothing.
 */
public class FakeBaselineStore : BaselineStore {
    private data class Key(val sim: SimSlot, val plmn: String, val metric: String, val areaKey: String, val bin: Int)

    private val lock = Any()
    private val snapshots = LinkedHashMap<Key, BaselineSnapshot>()
    private val iccidSims = HashMap<String, SimSlot>()

    /** Links the keyed ICCID hash [iccidHash] to [sim]. */
    public fun linkIccidHash(iccidHash: String, sim: SimSlot) {
        require(iccidHash.isNotEmpty()) { "An ICCID hash cannot be empty" }
        synchronized(lock) { iccidSims[iccidHash] = sim }
    }

    override suspend fun get(sim: SimSlot, plmn: String, metric: String, areaKey: String, bin: Int): BaselineSnapshot? =
        synchronized(lock) { snapshots[Key(sim, plmn, metric, areaKey, bin)] }

    override suspend fun forMetric(sim: SimSlot, metric: String): List<BaselineSnapshot> =
        synchronized(lock) { snapshots.values.filter { it.sim == sim && it.metric == metric } }

    override suspend fun put(snapshot: BaselineSnapshot) {
        synchronized(lock) {
            snapshots[Key(snapshot.sim, snapshot.plmn, snapshot.metric, snapshot.areaKey, snapshot.bin)] = snapshot
        }
    }

    override suspend fun resetForIccidHash(iccidHash: String): Int = synchronized(lock) {
        val sim = iccidSims[iccidHash] ?: return 0
        val doomed = snapshots.keys.filter { it.sim == sim }
        doomed.forEach { snapshots.remove(it) }
        doomed.size
    }
}

/**
 * An in-memory [AnalyzerStateStore]. It is thread-safe.
 *
 * A checkpoint is keyed by analyzer ID, version and SIM, so [get] never returns the checkpoint of
 * another version. The fake keeps every write at once, which is what the contract promises after
 * [put] returns.
 */
public class FakeAnalyzerStateStore : AnalyzerStateStore {
    private data class Key(val analyzerId: String, val version: Int, val sim: SimSlot)

    private val lock = Any()
    private val checkpoints = LinkedHashMap<Key, AnalyzerCheckpoint>()

    override suspend fun get(analyzerId: String, analyzerVersion: Int, sim: SimSlot): AnalyzerCheckpoint? =
        synchronized(lock) { checkpoints[Key(analyzerId, analyzerVersion, sim)] }

    override suspend fun put(checkpoint: AnalyzerCheckpoint) {
        synchronized(lock) {
            checkpoints[Key(checkpoint.analyzerId, checkpoint.analyzerVersion, checkpoint.sim)] = checkpoint
        }
    }

    override suspend fun delete(analyzerId: String): Int = synchronized(lock) {
        val doomed = checkpoints.keys.filter { it.analyzerId == analyzerId }
        doomed.forEach { checkpoints.remove(it) }
        doomed.size
    }
}
