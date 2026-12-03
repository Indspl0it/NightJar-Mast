package dev.nightjar.mast.core.api.store

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.CellSighting
import dev.nightjar.mast.core.api.model.entity.RawEventRef
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import nightjar.contract.v1.NormalizedEvent

/**
 * The store of normalized events.
 *
 * Ordering: every query returns events in ascending sequence number order. Ranges are inclusive at
 * both ends.
 *
 * Durability: [appendBatch] may delay the commit by at most 1 second, so that the store can write
 * many events in one transaction. After that time the events survive a process restart.
 *
 * Retention: [purgeBefore] removes old events. Events that an incident uses as evidence are kept.
 *
 * @since apiLevel 1
 */
public interface EventStore {
    /**
     * Appends [events]. Each event has its sequence number set by the event bus. An event whose
     * sequence number is already stored is ignored, so a repeated append does not make duplicates.
     * The commit may come up to 1 second later.
     */
    public suspend fun appendBatch(events: List<NormalizedEvent>)

    /** The events with a sequence number from [fromSeq] to [toSeq], at most [limit] of them. */
    public suspend fun bySeqRange(fromSeq: Long, toSeq: Long, limit: Int = EventQuery.DEFAULT_LIMIT): List<NormalizedEvent>

    /** The events that match [query]. */
    public suspend fun query(query: EventQuery): List<NormalizedEvent>

    /** The highest stored sequence number, or null when the store is empty. */
    public suspend fun maxSeq(): Long?

    /** The raw modem bytes that [ref] points to, or null when they are not stored any more. */
    public suspend fun resolveRaw(ref: RawEventRef): ByteArray?

    /**
     * Removes the events older than [cutoffWallMs], except the evidence of incidents. Returns the
     * number of removed events.
     */
    public suspend fun purgeBefore(cutoffWallMs: Long): Int
}

/**
 * The store of incidents and their findings.
 *
 * Ordering: lists are newest first, by start time, then by ID.
 *
 * @since apiLevel 1
 */
public interface IncidentStore {
    /**
     * Inserts or replaces [incident]. An incident with ID 0 is new: the store assigns an ID. Returns
     * the ID of the stored incident.
     */
    public suspend fun upsert(incident: Incident): IncidentId

    /** Adds [findings] to the incident [id]. A finding that the incident already has is not added again. */
    public suspend fun addFindings(id: IncidentId, findings: List<Finding>)

    /** The incident [id], or null when it does not exist. */
    public suspend fun get(id: IncidentId): Incident?

    /**
     * The incidents of [ids], with their findings, in no set order. An ID that does not exist is
     * left out. A store reads the findings of all of them with one statement; the default reads one
     * by one.
     */
    public suspend fun getMany(ids: Collection<IncidentId>): List<Incident> = ids.distinct().mapNotNull { get(it) }

    /** The open incidents. It emits the current list and then every change. */
    public fun observeOpen(): Flow<List<Incident>>

    /** The incidents that started from [fromMs] to [toMs] (inclusive), at most [limit]. */
    public suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident>

    /**
     * Like [list], for a caller that does not read [Incident.signals]. A store can leave the
     * findings out, so the read is cheaper; the other fields are the same as in [list]. The default
     * gives the full incidents.
     */
    public suspend fun listSummaries(fromMs: Long, toMs: Long, limit: Int): List<Incident> = list(fromMs, toMs, limit)

    /**
     * The summaries (see [listSummaries]) of the incidents of one [type] that started from [fromMs]
     * to [toMs] (inclusive), newest first, at most [limit]. A store filters by type before it
     * applies [limit], so a rare type is found among many incidents of other types. The default
     * reads every incident of the range.
     */
    public suspend fun listSummariesOfType(type: IncidentType, fromMs: Long, toMs: Long, limit: Int): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return listSummaries(fromMs, toMs, Int.MAX_VALUE).filter { it.type == type }.take(limit)
    }

    /**
     * The summaries (see [listSummaries]) of the incidents that name the cell [cellKey], newest first,
     * at most [limit]. A store reads only the incidents of the cell, so a cell card does not read
     * every incident of the phone. The default reads every incident.
     */
    public suspend fun incidentsForCell(cellKey: String, limit: Int): List<Incident> {
        require(limit >= 1) { "The limit must be 1 or more: $limit" }
        return listSummaries(0L, Long.MAX_VALUE, Int.MAX_VALUE)
            .filter { incident -> incident.cells.any { CellKeys.fromProto(it) == cellKey } }
            .take(limit)
    }

    /** Marks the incident [id] as reviewed by the user. Does nothing when it does not exist. */
    public suspend fun markReviewed(id: IncidentId)

    /** Sets the user verdict of the incident [id]. Does nothing when it does not exist. */
    public suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict)
}

/**
 * The store of cell sightings: where and when the phone saw each cell.
 *
 * Ordering: lists are newest first.
 *
 * @since apiLevel 1
 */
public interface CellStore {
    /** Adds or merges [sighting]. A sighting of the same cell, role, SIM and time replaces the earlier one. */
    public suspend fun upsertSighting(sighting: CellSighting)

    /** The latest sightings of [cellKey], at most [limit]. */
    public suspend fun get(cellKey: String, limit: Int = 100): List<CellSighting>

    /** The latest sighting of each cell with a location in [box], at most [limit] cells. */
    public suspend fun queryBox(box: GeoBox, limit: Int): List<CellSighting>

    /** The sightings of [cellKey] from [fromMs] to [toMs] (inclusive). */
    public suspend fun history(cellKey: String, fromMs: Long, toMs: Long): List<CellSighting>

    /**
     * The oldest sighting of [cellKey], or null when the phone never saw it. [get] gives the newest
     * sightings, so a cell with many sightings needs this call to find its first one.
     *
     * The default reads [history]. A database answers it with one row.
     */
    public suspend fun firstSighting(cellKey: String): CellSighting? =
        history(cellKey, 0L, Long.MAX_VALUE).minByOrNull { it.tsMs }
}

/**
 * The store of radio samples.
 *
 * Ordering: lists are oldest first. Ranges are inclusive at both ends.
 *
 * @since apiLevel 1
 */
public interface SampleStore {
    /** Appends cell samples. */
    public suspend fun appendSamples(samples: List<CellSample>)

    /** The cell samples of [sim] from [fromMs] to [toMs]. */
    public suspend fun samples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample>

    /**
     * The samples of [sim] from [fromMs] to [toMs] in which the network type, the NR state or the
     * serving cell differs from the sample before it. The first sample of the range is always in.
     * A phone writes a sample when the signal changes too, so most samples repeat the network type
     * and the cell of the one before; a caller that builds runs of network type and cell gets the
     * same runs from these rows and reads far fewer of them.
     *
     * The default reads [samples] and drops the repeats. A database drops them in SQL.
     */
    public suspend fun changeSamples(sim: SimSlot, fromMs: Long, toMs: Long): List<CellSample> {
        val out = ArrayList<CellSample>()
        var last: CellSample? = null
        for (sample in samples(sim, fromMs, toMs)) {
            val before = last
            if (before == null || before.netType != sample.netType || before.cellKey != sample.cellKey ||
                before.nrState != sample.nrState
            ) {
                out += sample
            }
            last = sample
        }
        return out
    }

    /**
     * The newest sample of [sim] with a time before [beforeMs] and not older than [lookBackMs] before
     * it, or null. A sample holds until the next one, so this sample is the state at [beforeMs].
     * The default reads [samples], the last hour first (a signal changes within minutes, so it nearly
     * always answers) and then the whole look-back; a database reads one row.
     */
    public suspend fun lastSampleBefore(sim: SimSlot, beforeMs: Long, lookBackMs: Long): CellSample? {
        if (beforeMs <= 0L || lookBackMs <= 0L) return null
        val oldest = (beforeMs - lookBackMs).coerceAtLeast(0L)
        for (reach in listOf(3_600_000L, lookBackMs)) {
            val start = maxOf(oldest, (beforeMs - reach).coerceAtLeast(0L))
            val found = samples(sim, start, beforeMs - 1).filter { it.tsMs in start until beforeMs }.maxByOrNull { it.tsMs }
            if (found != null || start == oldest) return found
        }
        return null
    }

    /**
     * The samples of [sim] from [fromMs] to [toMs] in buckets of [bucketMs]. A bucket without
     * samples is left out, never reported as zero.
     */
    public suspend fun rollups(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<SampleRollup>

    /**
     * The first sample of each serving cell that [sim] saw from [fromMs] to [toMs], oldest first,
     * at most [limit]. It is the list of cells of a time span, without reading every sample.
     * Samples without a cell are left out.
     *
     * The default reads [samples]. A database answers it with one grouped query.
     */
    public suspend fun firstSightings(sim: SimSlot, fromMs: Long, toMs: Long, limit: Int): List<CellSample> {
        if (limit <= 0) return emptyList()
        val first = LinkedHashMap<String, CellSample>()
        for (sample in samples(sim, fromMs, toMs)) {
            val key = sample.cellKey ?: continue
            val prior = first[key]
            if (prior == null || sample.tsMs < prior.tsMs) first[key] = sample
        }
        return first.values.sortedBy { it.tsMs }.take(limit)
    }

    /**
     * The start of each [bucketMs] bucket in [fromMs] up to but not including [toMs] in which
     * [sim] has samples, oldest first. It also counts the stored minute rollups, so a time after
     * the raw samples were removed still shows. It reads no sample rows into memory, so it is
     * the call for "was NightJar recording then", over days.
     *
     * The default reads [rollups] of the raw samples only. A store that keeps minute rollups
     * answers from them too.
     */
    public suspend fun activeBuckets(sim: SimSlot, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
        if (toMs <= fromMs) return emptyList()
        return rollups(sim, fromMs, toMs - 1, bucketMs).filter { it.samples > 0 }.map { it.bucketStartMs }
    }

    /** Removes samples older than [cutoffMs]. Returns the number removed. */
    public suspend fun purgeBefore(cutoffMs: Long): Int

    /**
     * What the stored neighbour data says about the serving cell [servingCellKey] for [sim]: the
     * newest advertised neighbour list of the cell, and the most neighbours that one measurement
     * report of the cell listed from [fromMs] to [toMs] (inclusive). A store without neighbour data
     * gives [NeighbourEvidence.UNKNOWN].
     */
    public suspend fun neighbourEvidence(
        sim: SimSlot,
        servingCellKey: String,
        fromMs: Long,
        toMs: Long,
    ): NeighbourEvidence = NeighbourEvidence.UNKNOWN
}

/**
 * The stored neighbour data of one serving cell.
 *
 * @property advertisedCount The number of neighbours in the newest advertised list (system
 *   information) of the cell. 0 means the cell advertised no neighbours. Null when the phone has no
 *   advertised list of the cell: Android does not give system information, so this needs modem logs.
 * @property reportedCount The most neighbours that one measurement report of the cell listed in the
 *   range. Null when no report of the cell is stored in the range.
 * @since apiLevel 1
 */
public data class NeighbourEvidence(
    public val advertisedCount: Int? = null,
    public val reportedCount: Int? = null,
) {
    init {
        require(advertisedCount == null || advertisedCount >= 0) { "A count cannot be negative." }
        require(reportedCount == null || reportedCount >= 0) { "A count cannot be negative." }
    }

    /** @since apiLevel 1 */
    public companion object {
        /** No neighbour data. */
        public val UNKNOWN: NeighbourEvidence = NeighbourEvidence()
    }
}

/**
 * The store of learned baselines.
 *
 * @since apiLevel 1
 */
public interface BaselineStore {
    /** The baseline with this key, or null when none is stored. */
    public suspend fun get(sim: SimSlot, plmn: String, metric: String, areaKey: String, bin: Int): BaselineSnapshot?

    /** All baselines of [sim] for [metric]. */
    public suspend fun forMetric(sim: SimSlot, metric: String): List<BaselineSnapshot>

    /** Inserts or replaces [snapshot]. */
    public suspend fun put(snapshot: BaselineSnapshot)

    /**
     * Removes every baseline of the SIM card with the keyed hash [iccidHash], for example after the
     * user changed the SIM card or asked for a reset. Returns the number removed.
     */
    public suspend fun resetForIccidHash(iccidHash: String): Int
}

/**
 * The store of analyzer checkpoints.
 *
 * Durability: a checkpoint survives a process restart after [put] returns.
 *
 * @since apiLevel 1
 */
public interface AnalyzerStateStore {
    /** The checkpoint of [analyzerId] version [analyzerVersion] for [sim], or null. */
    public suspend fun get(analyzerId: String, analyzerVersion: Int, sim: SimSlot): AnalyzerCheckpoint?

    /** Stores [checkpoint]. It replaces the earlier checkpoint of the same analyzer, version and SIM. */
    public suspend fun put(checkpoint: AnalyzerCheckpoint)

    /** Removes every checkpoint of [analyzerId], of all versions. Returns the number removed. */
    public suspend fun delete(analyzerId: String): Int
}
