package dev.nightjar.mast.replay.rescore

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.versioning.DescriptorArchive
import dev.nightjar.mast.recorder.replay.source.RecordedEventSource
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import dev.nightjar.mast.replay.engine.AnalyzerPin
import dev.nightjar.mast.replay.engine.AnalyzerRun
import dev.nightjar.mast.replay.engine.RecordedReplaySource
import dev.nightjar.mast.replay.engine.ReplayEngine
import dev.nightjar.mast.replay.engine.ReplayIncident
import dev.nightjar.mast.replay.engine.ReplayResult
import dev.nightjar.mast.replay.engine.ReplaySelection
import dev.nightjar.mast.replay.engine.ReplaySource
import dev.nightjar.mast.replay.engine.ReplayStats
import dev.nightjar.mast.replay.report.ReplayReport
import dev.nightjar.mast.replay.report.ReportDiff
import dev.nightjar.mast.replay.report.ReportIncident
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap
import java.util.UUID

/**
 * One "Re-check with the current rules" request.
 *
 * @property fromMs the start of the time range, wall clock, inclusive.
 * @property toMs the end of the time range, inclusive.
 * @property analyzers the analyzer versions to run. Empty runs every installed analyzer.
 * @property sims the SIM slots to re-check. Empty re-checks every slot. Device incidents always count.
 */
data class RescoreRequest(
    val fromMs: Long,
    val toMs: Long,
    val analyzers: List<AnalyzerPin> = emptyList(),
    val sims: Set<Int> = emptySet(),
) {
    init {
        require(fromMs in 0..toMs) { "A range starts at or before its end, at 0 or later." }
        require(sims.all { it >= 0 }) { "A SIM slot is 0 or more." }
        require(analyzers.map { it.id }.toSet().size == analyzers.size) { "An analyzer is named more than once." }
    }
}

/**
 * Which analyzer versions re-scored an incident, and when.
 *
 * @property analyzers the analyzer versions as `id@version`, sorted.
 * @property atMs when the user accepted the change, wall clock.
 */
data class RescoredBy(val analyzers: List<String>, val atMs: Long)

/**
 * Where an accepted re-check records [RescoredBy] for each incident it changed or added. The
 * incident model has no field for it, so the host keeps the record next to the incident.
 */
fun interface RescoreLog {
    suspend fun record(incident: IncidentId, by: RescoredBy)
}

/**
 * One incident whose verdict the re-check changes.
 *
 * @property live the stored incident when the plan was made.
 * @property replayed the incident that the selected versions give.
 * @property changes the names of the fields that differ, sorted.
 */
data class VerdictChange(val live: Incident, val replayed: Incident, val changes: List<String>)

/**
 * What a re-check would change. Nothing is changed until the user accepts it ([Rescorer.accept]).
 *
 * @property added incidents that the selected versions give and the live record does not have.
 * @property removed live incidents that the selected versions do not give.
 * @property changed live incidents that the selected versions give with another verdict.
 * @property sameVerdict live incidents that the selected versions give with the same verdict.
 * @property analyzers the analyzer versions that ran.
 * @property liveComplete false when the range held more live incidents than the re-check reads. The
 *   plan then compares only the newest ones, and [removed] can miss some.
 * @property problems what did not load or could not run, in plain words.
 */
data class RescorePlan(
    val token: String,
    val request: RescoreRequest,
    val added: List<Incident>,
    val removed: List<Incident>,
    val changed: List<VerdictChange>,
    val sameVerdict: Int,
    val analyzers: List<AnalyzerRun>,
    val liveComplete: Boolean,
    val problems: List<String>,
) {
    /** True when accepting the plan changes nothing. */
    val empty: Boolean get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

/**
 * The result of an accepted plan, per incident.
 *
 * @property updated live incidents whose verdict changed (a changed or removed incident).
 * @property added the IDs of the incidents added.
 * @property conflicts live incidents that changed after the plan, or that are still open. They
 *   stay as they are.
 * @property missing live incidents that no longer exist.
 * @property notLogged incidents that changed but whose [RescoredBy] record could not be written.
 * @property alreadyAccepted true when this plan was accepted before. Nothing changed the second time.
 */
data class AcceptResult(
    val updated: List<IncidentId>,
    val added: List<IncidentId>,
    val conflicts: List<IncidentId>,
    val missing: List<IncidentId>,
    val notLogged: List<IncidentId>,
    val alreadyAccepted: Boolean = false,
)

/**
 * Re-scores stored raw events with other analyzer versions and changes live incidents only when
 * the user accepts.
 *
 * - [recompute] replays the stored events of the range with the selected versions and compares
 *   the replayed incidents with the live ones: added, removed and verdict changed. Two incidents are
 *   the same incident when they have the same SIM slots, type and cluster and their wall-clock
 *   ranges overlap.
 * - [accept] writes the plan. A changed incident takes the replayed verdict, gates and findings. A
 *   removed incident keeps its record with the verdict Info, so the history stays. An added incident
 *   is stored closed. Each one gets a [RescoredBy] record.
 * - Races: before each write the live incident is read again. One that changed after the plan, or
 *   that is still open, is left as it is and reported as a conflict.
 * - Baselines: the replay reads every baseline as unknown, so a re-check never uses today's
 *   baseline in place of the one that was valid at the time of the events.
 *
 * @param engine the replay engine. Build its parts with [archiveLookup] so that older versions can run.
 * @param store the live incident store. Only [accept] writes to it.
 * @param log where accepted changes record [RescoredBy].
 * @param maxLive the most live incidents of one range that a re-check compares.
 * @param nowMs the wall clock.
 */
class Rescorer(
    private val engine: ReplayEngine,
    private val store: IncidentStore,
    private val log: RescoreLog,
    private val maxLive: Int = DEFAULT_MAX_LIVE,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxLive in 1..HARD_MAX_LIVE) { "The live limit is from 1 to $HARD_MAX_LIVE: $maxLive" }
    }

    private val writeLock = Mutex()
    private val accepted = LinkedHashSet<String>()

    /** Replays the events that the recorder stored in the range of [request] and makes a plan. */
    suspend fun recompute(request: RescoreRequest, recorded: RecordedEventSource): RescorePlan =
        recompute(request, RecordedReplaySource(recorded, ReplayRange(request.fromMs, request.toMs, request.sims)))

    /**
     * Replays [source] with the versions of [request] and makes a plan. Nothing is written.
     *
     * @throws dev.nightjar.mast.replay.engine.ReplayException when the source cannot be read.
     */
    suspend fun recompute(request: RescoreRequest, source: ReplaySource): RescorePlan {
        val result = engine.run(source, ReplaySelection(analyzers = request.analyzers, sims = request.sims))
        val listed = store.list(request.fromMs, request.toMs, maxLive + 1)
        return plan(request, listed.take(maxLive), listed.size <= maxLive, result)
    }

    /**
     * Writes [plan] to the live store. Each live incident is read again first; see [AcceptResult].
     * A plan is accepted at most once by this re-scorer.
     */
    suspend fun accept(plan: RescorePlan): AcceptResult = writeLock.withLock {
        if (plan.token in accepted) return@withLock AcceptResult(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), true)
        remember(plan.token)
        val by = RescoredBy(plan.analyzers.map { "${it.id}@${it.version}" }.sorted(), nowMs())
        val updated = ArrayList<IncidentId>()
        val added = ArrayList<IncidentId>()
        val conflicts = ArrayList<IncidentId>()
        val missing = ArrayList<IncidentId>()
        val notLogged = ArrayList<IncidentId>()

        suspend fun write(live: Incident, next: Incident) {
            val current = store.get(live.id)
            when {
                current == null -> missing += live.id
                current != live || current.open -> conflicts += live.id
                else -> {
                    store.upsert(next)
                    updated += live.id
                    if (!record(live.id, by)) notLogged += live.id
                }
            }
        }

        for (change in plan.changed) {
            val replayed = change.replayed
            write(
                change.live,
                change.live.copy(
                    verdict = replayed.verdict,
                    verdictBeforeGates = replayed.verdictBeforeGates,
                    gatesApplied = replayed.gatesApplied,
                    signals = replayed.signals,
                ),
            )
        }
        for (gone in plan.removed) write(gone, gone.copy(verdict = Verdict.INFO))
        for (new in plan.added) {
            val id = store.upsert(
                new.copy(
                    id = IncidentId(0),
                    open = false,
                    actionsTaken = emptyList(),
                    userVerdict = UserVerdict.NONE,
                    reviewed = false,
                ),
            )
            added += id
            if (!record(id, by)) notLogged += id
        }
        AcceptResult(updated, added, conflicts, missing, notLogged)
    }

    /** Writes one [RescoredBy] record. Returns false when the log refused it. */
    private suspend fun record(id: IncidentId, by: RescoredBy): Boolean = try {
        log.record(id, by)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        false
    }

    private fun remember(token: String) {
        accepted += token
        if (accepted.size > MAX_TOKENS) accepted.remove(accepted.first())
    }

    /** Compares [live] (complete when [liveComplete]) with the incidents of [result]. */
    internal fun plan(request: RescoreRequest, live: List<Incident>, liveComplete: Boolean, result: ReplayResult): RescorePlan {
        val wanted = live.filter { inScope(it, request) }
        val replayed = result.incidents.map { it.incident }
            .filter { it.startEpochMs in request.fromMs..request.toMs && inScope(it, request) }

        val liveRows = IdentityHashMap<ReportIncident, Incident>()
        val replayRows = IdentityHashMap<ReportIncident, Incident>()
        val liveReport = reportOf(wanted, liveRows)
        val replayReport = reportOf(replayed, replayRows)
        val diff = ReportDiff.diff(liveReport, replayReport)

        val changed = ArrayList<VerdictChange>()
        var same = 0
        for (pair in diff.changed) {
            val a = liveRows.getValue(pair.a)
            val b = replayRows.getValue(pair.b)
            if (a.verdict != b.verdict) changed += VerdictChange(a, b, pair.changes) else same++
        }
        same += wanted.size - diff.onlyA.size - diff.changed.size
        val problems = result.problems + BASELINE_NOTE +
            (if (liveComplete) emptyList() else listOf("The range has more than $maxLive incidents. Only the newest $maxLive are compared."))
        return RescorePlan(
            token = UUID.randomUUID().toString(),
            request = request,
            added = diff.onlyB.map { replayRows.getValue(it) },
            removed = diff.onlyA.map { liveRows.getValue(it) },
            changed = changed,
            sameVerdict = same,
            analyzers = result.analyzers,
            liveComplete = liveComplete,
            problems = problems,
        )
    }

    /** The report rows of [incidents], with the wall-clock range on both clocks, so live and replay compare. */
    private fun reportOf(incidents: List<Incident>, rows: IdentityHashMap<ReportIncident, Incident>): ReplayReport {
        val list = incidents.map { incident ->
            val row = ReplayReport.of(single(incident)).incidents.single()
            val wall = row.copy(range = row.range.copy(startNs = row.range.startMs, endNs = row.range.endMs))
            rows[wall] = incident
            wall
        }
        return ReplayReport(list, emptyList(), 0L, null, null, emptyList())
    }

    private fun single(incident: Incident) = ReplayResult(
        incidents = listOf(ReplayIncident(incident)),
        findings = emptyList(),
        analyzers = emptyList(),
        intents = emptyList(),
        stats = ReplayStats(),
        problems = emptyList(),
    )

    private fun inScope(incident: Incident, request: RescoreRequest): Boolean =
        request.sims.isEmpty() || incident.sims.any { it == SimSlot.DEVICE || it.index in request.sims }

    companion object {
        const val DEFAULT_MAX_LIVE: Int = 5_000
        const val HARD_MAX_LIVE: Int = 100_000
        private const val MAX_TOKENS = 64

        /** The plan note on baselines. */
        const val BASELINE_NOTE: String =
            "The re-check reads every baseline as unknown. It never uses today's baseline for older events."

        /**
         * The archived descriptor text of `id@version`, for [dev.nightjar.mast.replay.engine.ReplayParts],
         * so a re-check can run an older version for as long as the archive keeps it.
         */
        fun archiveLookup(archive: DescriptorArchive): (String, Int) -> String? = { id, version ->
            archive.provenance(id, version)?.sha256?.let { archive.descriptorText(id, version, it) }
        }
    }
}
