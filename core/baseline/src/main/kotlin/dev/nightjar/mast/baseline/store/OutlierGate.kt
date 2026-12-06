package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.AddResult
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.baseline.stats.MetricKind
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.model.Plmn

/** What happened to one sample. */
sealed interface RecordResult {
    /** The sample went to the statistics now, with this result. */
    data class Applied(val result: AddResult) : RecordResult

    /** An incident is open on the SIM. The sample is kept aside until the incident closes. */
    data object Held : RecordResult
}

/** The result of an incident open. */
enum class OpenResult {
    /** The incident is now open. New samples of its SIM are kept aside. */
    OPENED,

    /** The incident was open already. Nothing changed. */
    ALREADY_OPEN,
}

/** The result of an incident close. */
sealed interface CloseResult {
    /**
     * The incident is closed.
     *
     * @property folded Held samples that went to the statistics because every incident that
     *   covered them closed as information only.
     * @property discarded Held samples that were removed because an incident that covered them
     *   closed with a higher or unknown verdict.
     * @property stillHeld Held samples that wait for another open incident.
     */
    data class Closed(val folded: Int, val discarded: Int, val stillHeld: Int) : CloseResult

    /** The incident was not open on that SIM. Nothing changed. */
    data object NotOpen : CloseResult
}

/**
 * What a restore of saved held samples did.
 *
 * @property restored Samples that are held again.
 * @property discarded Saved samples that were removed: the SIM is not in the phone, the row is not
 *   valid, or the sample waits for no incident.
 * @property dropped Saved samples that were removed because the queue was full.
 */
data class HeldRestoreResult(val restored: Int, val discarded: Int, val dropped: Int)

/**
 * Keeps samples of a SIM aside while an incident is open on that SIM, so that a bin never learns
 * from attack data.
 *
 * - A held sample notes every incident open on its SIM when it came in. It goes to the statistics
 *   only when all of them closed with the verdict [Verdict.INFO]. A close with any other verdict,
 *   or with an unknown verdict, discards it.
 * - A sample that is not valid goes to the statistics at once, which drop and count it.
 * - At most [maxHeld] samples wait. A new sample over the limit removes the oldest held sample.
 * - At most [maxOpen] incidents are open. A new incident over the limit removes the oldest open
 *   incident as if it closed with an unknown verdict, so its samples are discarded.
 * - Every drop and discard is counted.
 *
 * Durability: the gate does no I/O. It records which held samples are new, changed or gone since the
 * last save that worked ([pendingChanges], [acknowledge]), and the store writes them. After a
 * process kill, [restore] puts the saved samples back with the incidents that they wait for. An
 * incident that closed while the app did not run is not known, so [reconcileRestored] removes the
 * samples that wait for an incident that is no longer open. That is the safe direction: a sample
 * that is not sure never reaches the statistics.
 *
 * This class is safe to call from many threads. It calls [stats] while it holds its own lock, and
 * [stats] never calls back, so the lock order is fixed.
 */
internal class OutlierGate(
    private val stats: BaselineStats,
    private val maxHeld: Int,
    private val maxOpen: Int,
) {
    private sealed interface Sample {
        val key: BaselineKey

        fun applyTo(stats: BaselineStats): AddResult

        fun toRow(id: Long, tainted: Boolean, waitingFor: List<Long>): HeldRow
    }

    private class Count(override val key: BaselineKey, val atMs: Long, val amount: Long) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addCount(key, atMs, amount)

        override fun toRow(id: Long, tainted: Boolean, waitingFor: List<Long>): HeldRow =
            row(id, key, HeldRow.KIND_COUNT, atMs, amount, 0L, tainted, waitingFor)
    }

    private class Trials(
        override val key: BaselineKey,
        val atMs: Long,
        val successes: Long,
        val trials: Long,
    ) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addTrials(key, atMs, successes, trials)

        override fun toRow(id: Long, tainted: Boolean, waitingFor: List<Long>): HeldRow =
            row(id, key, HeldRow.KIND_TRIALS, atMs, successes, trials, tainted, waitingFor)
    }

    private class Exposure(override val key: BaselineKey, val fromMs: Long, val toMs: Long) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addExposure(key, fromMs, toMs)

        override fun toRow(id: Long, tainted: Boolean, waitingFor: List<Long>): HeldRow =
            row(id, key, HeldRow.KIND_EXPOSURE, fromMs, toMs, 0L, tainted, waitingFor)
    }

    private data class OpenKey(val iccidHash: String, val id: IncidentId)

    private class HeldSample(var id: Long, val sample: Sample, val waitingFor: MutableSet<OpenKey>) {
        var tainted: Boolean = false

        /** Goes up at each change, so an acknowledged save never hides a change that came after it. */
        var version: Int = 0

        fun toRow(): HeldRow = sample.toRow(id, tainted, waitingFor.map { it.id.value }.sorted())
    }

    private val lock = Any()

    // Insertion order is open order: the first incident is the oldest.
    private val open = LinkedHashSet<OpenKey>()
    private val held = ArrayDeque<HeldSample>()
    private val byId = HashMap<Long, HeldSample>()
    private var heldDropped = 0L
    private var heldDiscarded = 0L
    private var heldFolded = 0L
    private var heldRestored = 0L
    private var incidentsEvicted = 0L

    // Durability bookkeeping. Guarded by lock.
    private var nextId = 1L
    private var restoreDone = false

    /** IDs of held samples whose row must be written. */
    private val dirtyUpserts = LinkedHashSet<Long>()

    /** IDs of rows that exist in the store (or may exist) and must be deleted. */
    private val dirtyDeletes = LinkedHashSet<Long>()

    /** IDs that have a row in the store, as far as the gate knows. */
    private val persisted = HashSet<Long>()

    /**
     * Rows of samples that folded into the statistics and whose delete is not written yet, with
     * the key each sample folded into. While a row is here, a kill restores the sample and folds it
     * a second time, so the store must not write the bins of its key. Guarded by lock.
     */
    private val foldedAwaitingDelete = HashMap<Long, BaselineKey>()

    /** Incidents that a restore opened and that no live open has confirmed yet. */
    private val unconfirmed = LinkedHashSet<OpenKey>()

    fun addCount(key: BaselineKey, atMs: Long, amount: Long): RecordResult =
        record(Count(key, atMs, amount), isValidCount(key, amount))

    fun addTrials(key: BaselineKey, atMs: Long, successes: Long, trials: Long): RecordResult =
        record(Trials(key, atMs, successes, trials), isValidTrials(key, successes, trials))

    fun addExposure(key: BaselineKey, fromMs: Long, toMs: Long): RecordResult =
        record(Exposure(key, fromMs, toMs), isValidExposure(key, fromMs, toMs))

    private fun record(sample: Sample, valid: Boolean): RecordResult = synchronized(lock) {
        val waitingFor = if (valid) openFor(sample.key.iccidHash) else emptySet()
        if (waitingFor.isEmpty()) return@synchronized RecordResult.Applied(sample.applyTo(stats))
        if (held.size >= maxHeld) {
            forget(held.removeFirst())
            heldDropped++
        }
        val entry = HeldSample(nextId++, sample, waitingFor.toMutableSet())
        held.addLast(entry)
        byId[entry.id] = entry
        dirtyUpserts.add(entry.id)
        RecordResult.Held
    }

    fun incidentOpened(iccidHash: String, id: IncidentId): OpenResult = synchronized(lock) {
        val openKey = OpenKey(iccidHash, id)
        if (openKey in open) {
            // A live open confirms an incident that a restore brought back.
            unconfirmed.remove(openKey)
            return@synchronized OpenResult.ALREADY_OPEN
        }
        openLocked(openKey)
        OpenResult.OPENED
    }

    fun incidentClosed(iccidHash: String, id: IncidentId, verdict: Verdict?): CloseResult = synchronized(lock) {
        val openKey = OpenKey(iccidHash, id)
        if (openKey !in open) return@synchronized CloseResult.NotOpen
        close(openKey, info = verdict == Verdict.INFO)
    }

    /** Removes every open incident and held sample of [iccidHash]. Returns the held samples removed. */
    fun dropSim(iccidHash: String): Int = synchronized(lock) {
        open.removeAll { it.iccidHash == iccidHash }
        unconfirmed.removeAll { it.iccidHash == iccidHash }
        var removed = 0
        val iterator = held.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.sample.key.iccidHash != iccidHash) continue
            iterator.remove()
            forget(entry)
            removed++
        }
        heldDiscarded += removed
        removed
    }

    /**
     * Puts saved held samples back, oldest first in the queue ahead of samples that came in since
     * the start. Rows of a SIM that is not in [keepSims], rows that are not valid and rows that wait
     * for no incident are deleted. A row that the gate holds already is skipped, so a second restore
     * changes nothing. The incidents that the samples wait for count as open until
     * [reconcileRestored] runs.
     */
    fun restore(rows: List<HeldRow>, keepSims: Set<String>): HeldRestoreResult = synchronized(lock) {
        // Only the first restore counts. Later saved rows may be this process's own rows.
        if (restoreDone) return@synchronized HeldRestoreResult(0, 0, 0)
        restoreDone = true
        val fresh = rows.distinctBy { it.id }
        if (fresh.isEmpty()) return@synchronized HeldRestoreResult(0, 0, 0)
        // A sample that came in before the restore has no saved row. It takes a new ID when a saved
        // row has its ID.
        val taken = fresh.mapTo(HashSet()) { it.id }
        nextId = maxOf(nextId, taken.max() + 1)
        for (entry in held.toList()) {
            if (entry.id !in taken) continue
            byId.remove(entry.id)
            dirtyUpserts.remove(entry.id)
            entry.id = nextId++
            byId[entry.id] = entry
            dirtyUpserts.add(entry.id)
        }
        var restored = 0
        var discarded = 0
        var dropped = 0
        // Newest first, each at the front, so the queue keeps its order and a full queue drops the
        // oldest saved samples.
        for (row in fresh.sortedByDescending { it.id }) {
            persisted.add(row.id)
            val sample = sampleOf(row)
            val waiting = row.waitingFor.mapTo(LinkedHashSet()) { OpenKey(row.iccidHash, IncidentId(it)) }
            if (sample == null || waiting.isEmpty() || row.iccidHash !in keepSims) {
                dirtyDeletes.add(row.id)
                discarded++
                continue
            }
            if (held.size >= maxHeld) {
                dirtyDeletes.add(row.id)
                dropped++
                continue
            }
            val entry = HeldSample(row.id, sample, waiting)
            entry.tainted = row.tainted
            held.addFirst(entry)
            byId[entry.id] = entry
            restored++
        }
        // Open the incidents after the queue is complete, because an open over the limit closes the
        // oldest incident and that close works on the queue.
        for (entry in held.toList()) {
            // An entry that an earlier open evicted is gone from the queue.
            if (entry.id !in taken || byId[entry.id] !== entry) continue
            for (key in entry.waitingFor.toList()) {
                if (key in open || key in unconfirmed) continue
                openLocked(key)
                unconfirmed.add(key)
            }
        }
        heldDiscarded += discarded
        heldRestored += restored
        HeldRestoreResult(restored, discarded, dropped)
    }

    /**
     * Closes, with an unknown verdict, every incident that a restore opened and that no live open
     * confirmed. The samples that wait for them are discarded. Call it when the open incidents are
     * known again. Returns the number of incidents that it closed.
     */
    fun reconcileRestored(): Int = synchronized(lock) {
        val keys = unconfirmed.toList()
        unconfirmed.clear()
        var closed = 0
        for (key in keys) {
            if (key !in open) continue
            close(key, info = false)
            closed++
        }
        closed
    }

    /** The changes to write, without clearing them. Call [acknowledge] after the write worked. */
    fun pendingChanges(): HeldChanges = synchronized(lock) {
        val rows = ArrayList<HeldRow>(dirtyUpserts.size)
        val versions = HashMap<Long, Int>(dirtyUpserts.size)
        for (id in dirtyUpserts) {
            val entry = byId[id] ?: continue
            rows.add(entry.toRow())
            versions[id] = entry.version
        }
        HeldChanges(rows, LinkedHashSet(dirtyDeletes), versions)
    }

    /**
     * Notes that [changes] are written. A sample that changed or left after [pendingChanges] gave
     * its row stays on the list of changes.
     */
    fun acknowledge(changes: HeldChanges): Unit = synchronized(lock) {
        for (id in changes.deleteIds) {
            dirtyDeletes.remove(id)
            persisted.remove(id)
            foldedAwaitingDelete.remove(id)
        }
        for (row in changes.upserts) {
            persisted.add(row.id)
            val entry = byId[row.id]
            when {
                // The sample left while the write ran: its row exists now and must go. It may have
                // folded while the write ran, so its key waits for the delete (the next save).
                entry == null -> {
                    dirtyDeletes.add(row.id)
                    sampleOf(row)?.let { foldedAwaitingDelete[row.id] = it.key }
                }
                entry.version == changes.versions[row.id] -> dirtyUpserts.remove(row.id)
            }
        }
    }

    /**
     * The keys that hold a sample whose held row still exists in the store. The bins of these keys
     * must not be written yet: a kill would restore the row and fold the sample again. The set
     * empties when [acknowledge] confirms the deletes. Take it after the bins were taken from the
     * statistics: a fold adds its key here before it reaches the statistics, under one lock.
     */
    fun keysAwaitingHeldDelete(): Set<BaselineKey> = synchronized(lock) {
        if (foldedAwaitingDelete.isEmpty()) emptySet() else foldedAwaitingDelete.values.toHashSet()
    }

    fun counters(): GateCounters = synchronized(lock) {
        GateCounters(
            openIncidents = open.size,
            held = held.size,
            heldDropped = heldDropped,
            heldDiscarded = heldDiscarded,
            heldFolded = heldFolded,
            incidentsEvicted = incidentsEvicted,
            heldRestored = heldRestored,
        )
    }

    private fun openFor(iccidHash: String): Set<OpenKey> = open.filterTo(HashSet()) { it.iccidHash == iccidHash }

    // Called with the lock held.
    private fun openLocked(openKey: OpenKey) {
        if (open.size >= maxOpen) {
            val eldest = open.first()
            incidentsEvicted++
            close(eldest, info = false)
        }
        open.add(openKey)
    }

    // Called with the lock held, for a sample that left the queue.
    private fun forget(entry: HeldSample) {
        byId.remove(entry.id)
        dirtyUpserts.remove(entry.id)
        if (entry.id in persisted) dirtyDeletes.add(entry.id)
    }

    // Called with the lock held, for a sample that stays in the queue and changed.
    private fun touched(entry: HeldSample) {
        entry.version++
        dirtyUpserts.add(entry.id)
    }

    // Called with the lock held.
    private fun close(openKey: OpenKey, info: Boolean): CloseResult.Closed {
        open.remove(openKey)
        unconfirmed.remove(openKey)
        var discarded = 0
        val iterator = held.iterator()
        val release = ArrayList<Sample>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.waitingFor.remove(openKey)) continue
            if (!info) entry.tainted = true
            if (entry.waitingFor.isNotEmpty()) {
                touched(entry)
                continue
            }
            // Read before forget: it tells whether a saved row exists for this sample.
            val hasSavedRow = entry.id in persisted
            iterator.remove()
            forget(entry)
            if (entry.tainted) {
                discarded++
            } else {
                release.add(entry.sample)
                if (hasSavedRow) foldedAwaitingDelete[entry.id] = entry.sample.key
            }
        }
        // Folded in arrival order, after the queue is consistent.
        release.forEach { it.applyTo(stats) }
        val folded = release.size
        heldFolded += folded
        heldDiscarded += discarded
        val stillHeld = held.count { entry -> entry.sample.key.iccidHash == openKey.iccidHash }
        return CloseResult.Closed(folded, discarded, stillHeld)
    }

    private companion object {
        fun isValidCount(key: BaselineKey, amount: Long): Boolean =
            key.metric.metric.kind != MetricKind.RATIO && amount >= 0L

        fun isValidTrials(key: BaselineKey, successes: Long, trials: Long): Boolean =
            key.metric.metric.kind == MetricKind.RATIO && trials >= 1L && successes in 0L..trials

        fun isValidExposure(key: BaselineKey, fromMs: Long, toMs: Long): Boolean =
            key.metric.metric.kind != MetricKind.RATIO && toMs > fromMs

        fun row(
            id: Long,
            key: BaselineKey,
            kind: Int,
            a: Long,
            b: Long,
            c: Long,
            tainted: Boolean,
            waitingFor: List<Long>,
        ): HeldRow = HeldRow(
            id = id,
            iccidHash = key.iccidHash,
            kind = kind,
            plmn = key.operatorPlmn.toString(),
            metric = key.metric.key,
            cluster = key.clusterKey,
            a = a,
            b = b,
            c = c,
            tainted = tainted,
            waitingFor = waitingFor,
        )

        /** The sample of a saved row, or null when any field is not valid. It never throws. */
        fun sampleOf(row: HeldRow): Sample? {
            val plmnParts = row.plmn.split('-')
            if (plmnParts.size != 2) return null
            val key = try {
                BaselineKey(
                    iccidHash = row.iccidHash,
                    operatorPlmn = Plmn(plmnParts[0], plmnParts[1]),
                    metric = MetricId.parse(row.metric) ?: return null,
                    clusterKey = row.cluster,
                )
            } catch (e: IllegalArgumentException) {
                return null
            }
            return when (row.kind) {
                HeldRow.KIND_COUNT -> if (isValidCount(key, row.b)) Count(key, row.a, row.b) else null
                HeldRow.KIND_TRIALS ->
                    if (isValidTrials(key, row.b, row.c)) Trials(key, row.a, row.b, row.c) else null
                HeldRow.KIND_EXPOSURE -> if (isValidExposure(key, row.a, row.b)) Exposure(key, row.a, row.b) else null
                else -> null
            }
        }
    }
}

/**
 * The counters of the outlier gate.
 *
 * @property openIncidents Incidents open now.
 * @property held Samples held now.
 * @property heldDropped Held samples removed because the queue was full.
 * @property heldDiscarded Held samples removed because an incident did not close as information
 *   only, or because the SIM was reset or removed.
 * @property heldFolded Held samples that went to the statistics after their incidents closed.
 * @property incidentsEvicted Open incidents removed because too many were open.
 * @property heldRestored Held samples that came back from the saved rows after a start.
 */
data class GateCounters(
    val openIncidents: Int,
    val held: Int,
    val heldDropped: Long,
    val heldDiscarded: Long,
    val heldFolded: Long,
    val incidentsEvicted: Long,
    val heldRestored: Long = 0L,
)
