package dev.nightjar.mast.baseline.store

import dev.nightjar.mast.baseline.stats.AddResult
import dev.nightjar.mast.baseline.stats.BaselineKey
import dev.nightjar.mast.baseline.stats.BaselineStats
import dev.nightjar.mast.baseline.stats.MetricKind
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict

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
 * Durability: memory only. A process kill discards the held samples, which never reach the
 * statistics. That is the safe direction. After a restart the caller opens the incidents that are
 * still open again.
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
    }

    private class Count(override val key: BaselineKey, val atMs: Long, val amount: Long) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addCount(key, atMs, amount)
    }

    private class Trials(
        override val key: BaselineKey,
        val atMs: Long,
        val successes: Long,
        val trials: Long,
    ) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addTrials(key, atMs, successes, trials)
    }

    private class Exposure(override val key: BaselineKey, val fromMs: Long, val toMs: Long) : Sample {
        override fun applyTo(stats: BaselineStats): AddResult = stats.addExposure(key, fromMs, toMs)
    }

    private data class OpenKey(val iccidHash: String, val id: IncidentId)

    private class HeldSample(val sample: Sample, val waitingFor: MutableSet<OpenKey>) {
        var tainted: Boolean = false
    }

    private val lock = Any()

    // Insertion order is open order: the first incident is the oldest.
    private val open = LinkedHashSet<OpenKey>()
    private val held = ArrayDeque<HeldSample>()
    private var heldDropped = 0L
    private var heldDiscarded = 0L
    private var heldFolded = 0L
    private var incidentsEvicted = 0L

    fun addCount(key: BaselineKey, atMs: Long, amount: Long): RecordResult {
        val valid = key.metric.metric.kind != MetricKind.RATIO && amount >= 0L
        return record(Count(key, atMs, amount), valid)
    }

    fun addTrials(key: BaselineKey, atMs: Long, successes: Long, trials: Long): RecordResult {
        val valid = key.metric.metric.kind == MetricKind.RATIO && trials >= 1L && successes in 0L..trials
        return record(Trials(key, atMs, successes, trials), valid)
    }

    fun addExposure(key: BaselineKey, fromMs: Long, toMs: Long): RecordResult {
        val valid = key.metric.metric.kind != MetricKind.RATIO && toMs > fromMs
        return record(Exposure(key, fromMs, toMs), valid)
    }

    private fun record(sample: Sample, valid: Boolean): RecordResult = synchronized(lock) {
        val waitingFor = if (valid) openFor(sample.key.iccidHash) else emptySet()
        if (waitingFor.isEmpty()) return@synchronized RecordResult.Applied(sample.applyTo(stats))
        if (held.size >= maxHeld) {
            held.removeFirst()
            heldDropped++
        }
        held.addLast(HeldSample(sample, waitingFor.toMutableSet()))
        RecordResult.Held
    }

    fun incidentOpened(iccidHash: String, id: IncidentId): OpenResult = synchronized(lock) {
        val openKey = OpenKey(iccidHash, id)
        if (openKey in open) return@synchronized OpenResult.ALREADY_OPEN
        if (open.size >= maxOpen) {
            val eldest = open.first()
            incidentsEvicted++
            close(eldest, info = false)
        }
        open.add(openKey)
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
        val before = held.size
        held.removeAll { it.sample.key.iccidHash == iccidHash }
        val removed = before - held.size
        heldDiscarded += removed
        removed
    }

    fun counters(): GateCounters = synchronized(lock) {
        GateCounters(
            openIncidents = open.size,
            held = held.size,
            heldDropped = heldDropped,
            heldDiscarded = heldDiscarded,
            heldFolded = heldFolded,
            incidentsEvicted = incidentsEvicted,
        )
    }

    private fun openFor(iccidHash: String): Set<OpenKey> = open.filterTo(HashSet()) { it.iccidHash == iccidHash }

    // Called with the lock held.
    private fun close(openKey: OpenKey, info: Boolean): CloseResult.Closed {
        open.remove(openKey)
        var discarded = 0
        val iterator = held.iterator()
        val release = ArrayList<Sample>()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.waitingFor.remove(openKey)) continue
            if (!info) entry.tainted = true
            if (entry.waitingFor.isNotEmpty()) continue
            iterator.remove()
            if (entry.tainted) discarded++ else release.add(entry.sample)
        }
        // Folded in arrival order, after the queue is consistent.
        release.forEach { it.applyTo(stats) }
        val folded = release.size
        heldFolded += folded
        heldDiscarded += discarded
        val stillHeld = held.count { entry -> entry.sample.key.iccidHash == openKey.iccidHash }
        return CloseResult.Closed(folded, discarded, stillHeld)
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
 */
data class GateCounters(
    val openIncidents: Int,
    val held: Int,
    val heldDropped: Long,
    val heldDiscarded: Long,
    val heldFolded: Long,
    val incidentsEvicted: Long,
)
