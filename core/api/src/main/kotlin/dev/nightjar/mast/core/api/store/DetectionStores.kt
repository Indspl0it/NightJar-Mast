package dev.nightjar.mast.core.api.store

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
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

    /** The open incidents. It emits the current list and then every change. */
    public fun observeOpen(): Flow<List<Incident>>

    /** The incidents that started from [fromMs] to [toMs] (inclusive), at most [limit]. */
    public suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident>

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
