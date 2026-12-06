package dev.nightjar.mast.correlation.incident

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.CloseReason
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.rules.RuleSet
import dev.nightjar.mast.correlation.signal.ClassifiedFinding
import dev.nightjar.mast.correlation.signal.PhenomenonMerger
import dev.nightjar.mast.correlation.signal.strength
import dev.nightjar.mast.correlation.types.IncidentTypeSelector
import dev.nightjar.mast.correlation.types.ModemCrashHistory
import dev.nightjar.mast.correlation.types.NearbySignal
import dev.nightjar.mast.correlation.types.SpecialConditions
import dev.nightjar.mast.correlation.types.TypedVerdict
import dev.nightjar.mast.correlation.verdict.CountedSignal
import dev.nightjar.mast.correlation.verdict.VerdictEngine
import dev.nightjar.mast.correlation.verdict.VerdictResult
import dev.nightjar.mast.correlation.verdict.VerdictSignal
import dev.nightjar.mast.correlation.verdict.VerdictTracker
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nightjar.contract.v1.CellKey
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong

/**
 * Turns groups of findings into incidents: verdict, type, folding, persistence, status.
 *
 * Input: each group snapshot from the grouper, after every finding it takes and when it closes
 * ([onGroup]), and every change of gate states ([onGateStates]).
 *
 * Rules:
 * - A group with a medium or strong signal opens an incident of any verdict (an alert-level
 *   incident). A group with a counted weak signal and no medium or strong signal (SIM-level,
 *   device-level and tower-level findings alike) opens an Info incident: its verdict is Info and
 *   never higher, it never notifies and it never changes the status. A group of corroboration
 *   signals only, or of weak signals that do not count (learning, unknown evidence), opens nothing:
 *   it joins an alert-level incident of the same SIM and tower inside the fold window, or it is
 *   held back and counted ([heldBackGroupCount]).
 * - A weak-only group joins an alert-level incident of the same SIM and tower first. Else it folds
 *   into an Info incident of the same SIM and incident type that started on the same local day and
 *   whose last activity is inside the fold window: on the same tower for a group with a tower, and
 *   among the groups without a tower (SIM-level or device-level) otherwise. Else it opens a new Info
 *   incident. Weak signals never raise an incident above Info: an incident that no medium or strong
 *   signal ever joined stays Info, whatever its linked signals are.
 * - A medium or strong group that finds no alert-level incident to fold into takes over the newest
 *   Info incident of the same SIM and tower inside the fold window, so the weak evidence on that
 *   tower counts with the new signal. The verdict rise that follows can notify; the weak
 *   signals alone never did.
 * - A group is mapped to one incident. Each new finding re-evaluates that incident.
 * - Folding: a new group on the same SIM and cluster as an incident whose last activity is at
 *   most [IncidentConfig.foldWindowMs] before the group starts goes into that incident when its
 *   counted signal keys are a subset of the incident's keys and its verdict is not higher. The
 *   fold count grows by one and the time range extends. No new row, and the change does not raise
 *   the verdict, so no notification follows. When its verdict is higher, it also folds into that
 *   incident, and the raised verdict creates a notification. Otherwise, and for a different SIM or
 *   cluster, or an unknown cluster, the group opens a new incident.
 * - The verdict of an incident only rises while it is open. A gate that stops firing can give back
 *   a verdict that the gate had lowered.
 * - The verdict and its evidence (counted signals, fired gates, type) always come from one
 *   evaluation: the one that set the held verdict (see [VerdictTracker.replaces]).
 * - An incident is open while at least one of its groups is open. A fold reopens a closed incident.
 * - Every change is stored through [IncidentStore] before it is published. The stored user
 *   verdict, review state and actions are kept.
 * - [status] is the worst verdict of the incidents that count, see [StatusCalculator].
 *
 * Concurrency, in three stages, each with its own lock, so no store call and no emit runs under
 * the state lock:
 * 1. State: the incident state is computed under the state lock. The resulting writes go into an
 *    ordered queue before the lock is released, so the queue has the order of the state changes.
 * 2. Store: one writer at a time takes the queue in order and stores each change. The caller
 *    waits until its own changes are stored, and a store error goes to that caller.
 * 3. Publish: stored changes go into a second ordered queue, and one publisher at a time emits
 *   them. A caller that finds another publisher at work leaves its events to it and returns, so a
 *   slow subscriber holds back at most that one publisher, never the state, the store or the status.
 *   Only when [MAX_QUEUED_EVENTS] events wait does a caller also wait.
 *
 * The status computation reads without any lock held while it reads the store. The computation
 * that started last wins, so the status never goes back to the result of an older read; the status
 * and its next change time are published together.
 */
@Suppress("TooManyFunctions")
public class IncidentManager(
    private val store: IncidentStore,
    private val selector: IncidentTypeSelector,
    private val classify: (Finding) -> ClassifiedFinding,
    private val clock: WallClock,
    private val learningCapped: (ClassifiedFinding) -> Boolean = { false },
    private val merger: PhenomenonMerger = PhenomenonMerger(),
    private val crashHistory: ModemCrashHistory = ModemCrashHistory(),
    private val config: IncidentConfig = IncidentConfig(),
    private val rules: RuleSet = RuleSet(emptyList()),
    /** The time zone that gives the local day on which an Info incident folds. Read at each fold. */
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) : IncidentStream {

    // Stage 1: the state lock. It guards tracked, groupToIncident, nextKey, gateStates and every Tracked.
    private val mutex = Mutex()
    private val conditions = SpecialConditions(selector)
    private val tracked = LinkedHashMap<Long, Tracked>()
    private val groupToIncident = HashMap<Long, Long>()
    private var nextKey = 1L
    private var gateStates: Map<GateId, Boolean> = emptyMap()

    // Stage 2: the ordered write queue and the writer.
    private val outboxLock = Any()
    private val outbox = ArrayDeque<Batch>()
    private val writer = Mutex()

    // Stage 3: the ordered event queue and the publisher.
    private val publishLock = Any()
    private val publishQueue = ArrayDeque<IncidentEvent>()
    private val publisher = Mutex()
    private val events = MutableSharedFlow<IncidentEvent>(extraBufferCapacity = EVENT_BUFFER)

    // Status: the computation with the highest ticket wins.
    private val statusTickets = AtomicLong(0L)
    private val statusLock = Any()
    private val statusState = MutableStateFlow(StatusResult.ALL_CLEAR)
    private var publishedTicket = 0L
    private var statusChangeAtMs: Long? = null

    // Groups that no incident took and that opened none. Read without the state lock.
    private val heldBackGroups = AtomicLong(0L)

    /**
     * The number of group snapshots that opened no incident and found none to join: groups of
     * corroboration signals only, and groups whose weak signals do not count (learning, unknown
     * evidence).
     */
    public fun heldBackGroupCount(): Long = heldBackGroups.get()

    /** The status verdict. It changes after each incident change and each [refreshStatus]. */
    public val status: StateFlow<StatusResult> = statusState.asStateFlow()

    override fun updates(): Flow<IncidentUpdate> = events.map { it.update }

    /** Every incident change with its correlation detail. Hot, no replay. */
    public fun events(): SharedFlow<IncidentEvent> = events.asSharedFlow()

    /** Processes one snapshot of [group]: a new finding, or the group closed. */
    public suspend fun onGroup(group: FindingGroup) {
        onGroups(listOf(group))
    }

    /** Processes [groups], for example the groups that closed in one step. */
    public suspend fun onGroups(groups: List<FindingGroup>) {
        if (groups.isEmpty()) return
        val batch = Batch()
        try {
            mutex.withLock {
                try {
                    groups.forEach { process(it, batch) }
                } finally {
                    // The changes made before an error are stored too, so memory and store agree.
                    enqueue(batch)
                }
            }
        } finally {
            commit(batch)
        }
        refreshStatus()
    }

    /**
     * Replaces the gate states and re-evaluates every open incident. The status is computed only
     * when an incident changed.
     */
    public suspend fun onGateStates(states: Map<GateId, Boolean>) {
        val batch = Batch()
        try {
            mutex.withLock {
                if (states == gateStates) return@withLock
                gateStates = states.toMap()
                val atMs = clock.nowMs()
                try {
                    for (incident in tracked.values.filter { it.open }) {
                        reevaluate(incident, VerdictCause.GATE_CHANGE, change = null, fold = false, atMs = atMs, batch)
                    }
                } finally {
                    enqueue(batch)
                }
            }
        } finally {
            commit(batch)
        }
        // The status follows the stored verdicts: with no incident change it cannot change, so
        // the store is not read. The tick calls this on every run.
        if (batch.writes.isNotEmpty()) refreshStatus()
    }

    /**
     * Closes every stored open incident that this manager does not track, and returns the close
     * updates. Call it once at start: after a process restart the groups of a stored open incident
     * are gone, so nothing would ever close it, it would stay in the open list for ever and the
     * status would count it as current. The end time, verdict, user verdict and actions are kept.
     */
    public suspend fun closeOrphans(): List<IncidentUpdate> {
        val stored = store.observeOpen().first()
        val batch = Batch()
        mutex.withLock {
            val known = tracked.values.mapTo(HashSet()) { it.storeId }
            for (orphan in stored) {
                if (!orphan.open || orphan.id.value in known) continue
                val closed = orphan.copy(open = false)
                batch.writes += Write(target = null, closed, IncidentChange.CLOSED, orphan.verdict, toEvent = null)
            }
            enqueue(batch)
        }
        commit(batch)
        if (batch.updates.isNotEmpty()) refreshStatus()
        return batch.updates.toList()
    }

    /** The group entries that the incident [id] keeps in memory, or 0 when it is not in memory. */
    internal suspend fun groupEntryCount(id: IncidentId): Int =
        mutex.withLock { find(id)?.groupSignals?.size ?: 0 }

    /** The verdict history of the incident [id], oldest first, or empty when it is not in memory. */
    public suspend fun verdictHistory(id: IncidentId): List<VerdictChange> =
        mutex.withLock { find(id)?.history?.toList().orEmpty() }

    /** The incidents in memory, newest activity first. */
    public suspend fun trackedIncidents(): List<Incident> =
        mutex.withLock { tracked.values.mapNotNull { it.current() }.sortedByDescending { it.endEpochMs } }

    /**
     * Computes the status again from the stored incidents of the last 24 h and the incidents in
     * memory, and drops closed incidents that can no longer fold or link. Call it after the user
     * reviews an incident and at [nextStatusChangeInMs], so a closed incident leaves the status after 24 h.
     *
     * Returns the published status: this result, or the result of a computation that started later.
     */
    public suspend fun refreshStatus(): StatusResult {
        val ticket = statusTickets.incrementAndGet()
        val now = clock.nowMs()
        val stored = storedStatusWindow(now)
        val live = mutex.withLock {
            prune(now)
            tracked.values.mapNotNull { incident -> incident.current()?.let { incident.mergeKey() to it } }
        }
        val merged = LinkedHashMap<Long, Incident>()
        stored.forEach { merged[it.id.value] = it }
        live.forEach { (key, incident) ->
            val saved = merged[key]
            merged[key] = if (saved == null) incident else incident.copy(reviewed = saved.reviewed)
        }
        val result = StatusCalculator.compute(merged.values, now)
        // A closed incident that the user did not review leaves the status 24 h after it opened.
        val changeAt = merged.values
            .filter { StatusCalculator.counts(it, now) && !it.open }
            .minOfOrNull { it.startEpochMs + StatusCalculator.WINDOW_MS }
        return synchronized(statusLock) {
            if (ticket > publishedTicket) {
                publishedTicket = ticket
                statusChangeAtMs = changeAt
                statusState.value = result
            }
            statusState.value
        }
    }

    /**
     * The stored alert incidents (Suspicious or Threat, never Info) of the last 24 h, newest first,
     * without their findings (the status does not read them). The status never counts an Info
     * incident, and the store filters Info out before it applies the page limit, so any number of
     * newer Info incidents cannot push an older alert out of the status. When a page is full, the
     * next page starts at the oldest start time of the page. That time is inclusive, so the next
     * page is wider by the number of rows already read at that time: a run of alerts with one start
     * time never stalls the read, even with a limit of 1. The read ends after [MAX_STATUS_PAGES]
     * pages, when a page is not full, or when a page holds nothing older.
     */
    private suspend fun storedStatusWindow(now: Long): List<Incident> {
        val from = now - StatusCalculator.WINDOW_MS
        val limit = config.statusLookbackLimit
        val widest = maxOf(limit, MAX_STATUS_PAGE_LIMIT)
        val seen = LinkedHashMap<Long, Incident>()
        var to = now
        var pageLimit = limit
        var pages = 0
        while (pages++ < MAX_STATUS_PAGES) {
            val rows = store.listAlertSummaries(from, to, pageLimit)
            rows.forEach { seen[it.id.value] = it }
            if (rows.size < pageLimit) break
            val oldest = rows.minOf { it.startEpochMs }
            if (oldest < from) break
            to = oldest
            val tied = seen.values.count { it.startEpochMs == oldest }
            pageLimit = (limit.toLong() + tied).coerceAtMost(widest.toLong()).toInt()
        }
        return seen.values.toList()
    }

    /**
     * The time in milliseconds until the status changes by itself (a closed incident leaves the
     * 24 h window), at least 1, or null when no such time is known. A caller that calls
     * [refreshStatus] at that time needs no periodic check.
     */
    public fun nextStatusChangeInMs(): Long? {
        val at = synchronized(statusLock) { statusChangeAtMs } ?: return null
        return (at - clock.nowMs()).coerceAtLeast(1L)
    }

    /**
     * True when the status may have changed by itself since it was last computed: the time of
     * [nextStatusChangeInMs] has come. Reads no store.
     */
    public fun statusDue(): Boolean {
        val at = synchronized(statusLock) { statusChangeAtMs } ?: return false
        return clock.nowMs() >= at
    }

    // ----- Stage 2 and 3: store and publish, never under the state lock -----

    /** Adds [batch] to the write queue. Call it under the state lock, so the queue keeps its order. */
    private fun enqueue(batch: Batch) {
        if (batch.writes.isNotEmpty()) synchronized(outboxLock) { outbox.addLast(batch) }
    }

    /**
     * Stores every queued batch in order, up to and including [batch], then publishes. Throws the
     * first store error of [batch]. A batch stays at the head of the queue until all its writes ran,
     * so a cancelled writer leaves the rest to the next one.
     */
    private suspend fun commit(batch: Batch) {
        if (batch.writes.isEmpty()) return
        writer.withLock {
            while (true) {
                val next = synchronized(outboxLock) { outbox.firstOrNull() } ?: break
                storeAll(next)
                synchronized(outboxLock) { outbox.removeFirst() }
            }
        }
        publish()
        batch.failure?.let { throw it }
    }

    private suspend fun storeAll(batch: Batch) {
        while (batch.next < batch.writes.size) {
            val write = batch.writes[batch.next]
            try {
                persist(write, batch)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // Each write holds the full incident, so the next change of it stores it again.
                if (batch.failure == null) batch.failure = e
            }
            batch.next++
        }
    }

    private suspend fun persist(write: Write, batch: Batch) {
        val target = write.target
        val row = if (target == null) {
            write.draft
        } else {
            val id = target.storeId
            val stored = if (id != 0L) store.get(IncidentId(id)) else null
            write.draft.copy(
                id = IncidentId(id),
                actionsTaken = stored?.actionsTaken.orEmpty(),
                userVerdict = stored?.userVerdict ?: UserVerdict.NONE,
                reviewed = stored?.reviewed ?: false,
            )
        }
        val id = store.upsert(row)
        target?.storeId = id.value
        val update = IncidentUpdate(row.copy(id = id), write.change, write.previous)
        batch.updates += update
        val toEvent = write.toEvent ?: return
        synchronized(publishLock) { publishQueue.addLast(toEvent(update)) }
    }

    /**
     * Emits the queued events in order. When another publisher is at work, it takes these events
     * too and this call returns at once, unless [MAX_QUEUED_EVENTS] events wait: then it waits for
     * its turn, so the queue stays bounded.
     */
    private suspend fun publish() {
        while (true) {
            val full = synchronized(publishLock) { publishQueue.size > MAX_QUEUED_EVENTS }
            if (full) publisher.lock() else if (!publisher.tryLock()) return
            try {
                while (true) {
                    val next = synchronized(publishLock) { publishQueue.removeFirstOrNull() } ?: break
                    try {
                        events.emit(next)
                    } catch (e: CancellationException) {
                        synchronized(publishLock) { publishQueue.addFirst(next) }
                        throw e
                    }
                }
            } finally {
                publisher.unlock()
            }
            // An event queued after the last check and before the unlock has no publisher yet.
            if (synchronized(publishLock) { publishQueue.isEmpty() }) return
        }
    }

    // ----- Stage 1: under the state lock, no I/O -----

    private fun find(id: IncidentId): Tracked? =
        if (id.value == 0L) null else tracked.values.firstOrNull { it.storeId == id.value }

    private fun process(group: FindingGroup, batch: Batch) {
        val signals = signalsOf(group)
        val mapped = groupToIncident[group.id]?.let { tracked[it] }
        if (mapped != null) {
            mapped.take(group, signals, config.maxFindingsPerIncident)
            if (!group.open) groupToIncident.remove(group.id)
            val change = if (mapped.open) IncidentChange.UPDATED else IncidentChange.CLOSED
            reevaluate(mapped, VerdictCause.SIGNAL, change, fold = false, atMs = group.lastEpochMs, batch)
            return
        }
        // A medium or strong signal opens an incident of any verdict. A counted weak signal opens
        // an Info incident, whatever its tower (a SIM-level or device-level finding has none).
        // Corroboration alone opens nothing: it joins an alert-level incident or it is held back and
        // counted. When a medium or strong signal joins the group later, the next snapshot of the
        // group opens (or takes over) the incident with every finding of the group.
        val opening = openingOf(signals)
        val target = foldTarget(group, signals, opening)
        if (target != null) {
            target.foldCount = saturatingInc(target.foldCount)
            target.take(group, signals, config.maxFindingsPerIncident)
            if (group.open) groupToIncident[group.id] = target.key
            val change = if (target.open) IncidentChange.UPDATED else IncidentChange.CLOSED
            reevaluate(target, VerdictCause.FOLD, change, fold = true, atMs = group.lastEpochMs, batch)
            return
        }
        if (opening == Opening.NONE) {
            heldBackGroups.incrementAndGet()
            return
        }
        open(group, signals, batch)
    }

    /** What a group of [VerdictSignal]s can open. */
    private enum class Opening {
        /** A medium or strong signal: an incident of any verdict. */
        ALERT,

        /** Counted weak signals and no medium or strong signal: an Info incident, never higher. */
        INFO,

        /** Nothing: only corroboration, or weak signals that do not count. */
        NONE,
    }

    /**
     * What [signals] can open. A medium or strong signal gives [Opening.ALERT], also one that does
     * not count (the verdict then says Info). Else a weak signal that counts (no learning cap, no
     * unknown evidence) gives [Opening.INFO]. This holds for every weak signal: the verdict table
     * gives Info for weak signals alone, so a weak signal can never open an alert-level incident.
     */
    private fun openingOf(signals: List<VerdictSignal>): Opening = when {
        signals.any { isOpener(it) } -> Opening.ALERT
        signals.any { it.signal.signalClass == SignalClass.WEAK && it.exclusion() == null } -> Opening.INFO
        else -> Opening.NONE
    }

    private fun open(group: FindingGroup, signals: List<VerdictSignal>, batch: Batch) {
        val incident = Tracked(key = nextKey++, sim = group.sim, clusterKey = group.clusterKey, firstGroup = group)
        incident.take(group, signals, config.maxFindingsPerIncident)
        val evaluation = evaluate(incident)
        incident.evidence = evaluation
        incident.verdict = evaluation.typed.verdict
        incident.beforeGates = maxVerdict(evaluation.typed.verdictBeforeGates, incident.verdict)
        val opened = VerdictChange(group.firstEpochMs, incident.verdict, incident.beforeGates, VerdictCause.OPENED)
        incident.addHistory(opened, config.maxHistory)
        val draft = build(incident, evaluation)
        incident.last = draft
        tracked[incident.key] = incident
        if (group.open) groupToIncident[group.id] = incident.key
        val toEvent = eventOf(incident, evaluation, fold = false, cause = VerdictCause.OPENED)
        batch.writes += Write(incident, draft, IncidentChange.OPENED, previous = null, toEvent)
    }

    /**
     * Evaluates [incident] again and queues the store and publish of the change. With [change] null
     * (a gate change), nothing is queued unless the verdict, the type or the fired gates changed.
     *
     * The new evaluation replaces the held one only when its verdict is higher, or the same with a
     * verdict before gates that is not lower. Otherwise the held evaluation stays, with its own
     * counted signals, gates and type, so the verdict always agrees with its evidence.
     */
    @Suppress("LongParameterList")
    private fun reevaluate(
        incident: Tracked,
        cause: VerdictCause,
        change: IncidentChange?,
        fold: Boolean,
        atMs: Long,
        batch: Batch,
    ) {
        val previous = incident.verdict
        val previousBuilt = incident.last
        val fresh = evaluate(incident)
        val held = incident.evidence
        val freshBefore = maxVerdict(fresh.typed.verdictBeforeGates, fresh.typed.verdict)
        val shown = if (
            held == null ||
            VerdictTracker.replaces(fresh.typed.verdict, freshBefore, incident.verdict, incident.beforeGates)
        ) {
            fresh
        } else {
            held
        }
        incident.evidence = shown
        val verdict = maxVerdict(previous, shown.typed.verdict)
        val beforeGates = maxVerdict(shown.typed.verdictBeforeGates, verdict)
        val changedVerdict = verdict != previous || beforeGates != incident.beforeGates
        incident.verdict = verdict
        incident.beforeGates = beforeGates
        if (changedVerdict) incident.addHistory(VerdictChange(atMs, verdict, beforeGates, cause), config.maxHistory)
        val draft = build(incident, shown)
        if (change == null) {
            val same = previousBuilt != null &&
                previousBuilt.verdict == draft.verdict &&
                previousBuilt.verdictBeforeGates == draft.verdictBeforeGates &&
                previousBuilt.type == draft.type &&
                previousBuilt.gatesApplied == draft.gatesApplied
            if (same) return
        }
        incident.last = draft
        // A folded repeat that does not raise the verdict is still published as an update, but
        // its verdict did not rise, so it never creates a notification.
        val folded = fold && !verdict.isAbove(previous)
        val toEvent = eventOf(incident, shown, folded, cause)
        batch.writes += Write(incident, draft, change ?: IncidentChange.UPDATED, previous, toEvent)
    }

    /** The event of a change, from the state at this point; the stored incident is added after the write. */
    private fun eventOf(
        incident: Tracked,
        evaluation: Evaluation,
        fold: Boolean,
        cause: VerdictCause,
    ): (IncidentUpdate) -> IncidentEvent {
        val clusterKey = incident.clusterKey
        val states = gateStates
        val history = incident.history.toList()
        return { update ->
            IncidentEvent(
                update = update,
                clusterKey = clusterKey,
                card = evaluation.typed.card,
                result = evaluation.result,
                typed = evaluation.typed,
                signals = evaluation.signals,
                gateStates = states,
                folded = fold,
                cause = cause,
                history = history,
            )
        }
    }

    /**
     * Evaluates [incident]. The link window of the special conditions counts back from the latest
     * finding of the incident, so replay gives the same result as live use.
     */
    private fun evaluate(incident: Tracked): Evaluation {
        val all = incident.groupSignals.values.flatten()
        val signals = crashHistory.reclassify(all, incident.clusterKey)
        val result = VerdictEngine.evaluate(signals, gateStates)
        val conditioned = conditions.apply(result, nearbyFor(incident), incident.endMs, signals)
        // An incident that no medium or strong signal ever joined is an Info incident. Signals of
        // other incidents that link into it never lift it: weak evidence alone is never above Info.
        val typed = if (incident.alertLevel) {
            conditioned
        } else {
            conditioned.copy(verdict = Verdict.INFO, verdictBeforeGates = Verdict.INFO, linked = emptyList())
        }
        incident.counted = result.counted
        return Evaluation(signals, result, typed)
    }

    /** The counted signals of the other incidents on the same SIM and known cluster. */
    private fun nearbyFor(incident: Tracked): List<NearbySignal> {
        val cluster = incident.clusterKey ?: return emptyList()
        return tracked.values.asSequence()
            .filter { it !== incident && it.sim == incident.sim && it.clusterKey == cluster }
            .flatMap { other -> other.counted.asSequence().map { NearbySignal(other.mergeKey(), it, latestMs(it)) } }
            .toList()
    }

    /** The incident that [group] folds into, or null. See the class rules for each [opening]. */
    private fun foldTarget(group: FindingGroup, signals: List<VerdictSignal>, opening: Opening): Tracked? =
        when (opening) {
            Opening.ALERT -> alertFoldTarget(group, signals)
            Opening.INFO -> infoFoldTarget(group, signals)
            // Corroboration only: it supports an alert-level incident of the same SIM and tower.
            Opening.NONE -> sameTower(group)?.filter { it.alertLevel }?.maxByOrNull { it.endMs }
        }

    /** The incidents of the same SIM and tower as [group] inside the fold window, or null with no tower. */
    private fun sameTower(group: FindingGroup): List<Tracked>? {
        val cluster = group.clusterKey ?: return null
        return tracked.values.filter { it.sim == group.sim && it.clusterKey == cluster && inFoldWindow(group, it) }
    }

    private fun inFoldWindow(group: FindingGroup, incident: Tracked): Boolean =
        group.firstEpochMs - incident.endMs <= config.foldWindowMs

    /**
     * The target of a group with a medium or strong signal. The newest alert-level incident of the
     * same SIM and tower takes it when its verdict is higher or its signal keys are a subset of the
     * incident's keys. Else the newest Info incident of the same SIM and tower takes it over, so the
     * weak evidence on that tower counts with the new signal. Else null: the group opens an incident.
     */
    private fun alertFoldTarget(group: FindingGroup, signals: List<VerdictSignal>): Tracked? {
        val cluster = group.clusterKey ?: return null
        val candidates = sameTower(group).orEmpty()
        val candidate = candidates.filter { it.alertLevel }.maxByOrNull { it.endMs }
        if (candidate != null) {
            val own = VerdictEngine.evaluate(crashHistory.reclassify(signals, cluster), gateStates)
            val ownVerdict = conditions.apply(own, nearbyFor(candidate), group.lastEpochMs).verdict
            val ownKeys = own.counted.map { it.key }.toSet()
            val candidateKeys = candidate.signature()
            if (ownVerdict.isAbove(candidate.verdict) || candidateKeys.containsAll(ownKeys)) return candidate
        }
        return candidates.filter { !it.alertLevel }.maxByOrNull { it.endMs }
    }

    /**
     * The target of a group of counted weak signals. A group with a tower joins the newest alert-level
     * incident of the same SIM and tower. Else, with or without a tower (a SIM-level or device-level
     * finding has none), the newest Info incident of the same SIM, same tower (or none), same incident
     * type and same local day, inside the fold window, takes it. Else null: the group opens an Info
     * incident.
     */
    private fun infoFoldTarget(group: FindingGroup, signals: List<VerdictSignal>): Tracked? {
        sameTower(group)?.filter { it.alertLevel }?.maxByOrNull { it.endMs }?.let { return it }
        val type = typeOfGroup(group, signals)
        return tracked.values
            .filter { !it.alertLevel && it.sim == group.sim && it.clusterKey == group.clusterKey }
            .filter { inFoldWindow(group, it) && it.last?.type == type && sameLocalDay(group.firstEpochMs, it.startMs) }
            .maxByOrNull { it.endMs }
    }

    /** The incident type that a group of [signals] gets on its own. */
    private fun typeOfGroup(group: FindingGroup, signals: List<VerdictSignal>): IncidentType {
        val result = VerdictEngine.evaluate(signals, gateStates)
        return conditions.apply(result, emptyList(), group.lastEpochMs, signals).incidentType
    }

    /** True when both times are on one calendar day of the current time zone. */
    private fun sameLocalDay(aMs: Long, bMs: Long): Boolean {
        val z = zone()
        return Instant.ofEpochMilli(aMs).atZone(z).toLocalDate() == Instant.ofEpochMilli(bMs).atZone(z).toLocalDate()
    }

    private fun signalsOf(group: FindingGroup): List<VerdictSignal> {
        val timeKnown = group.closeReason != CloseReason.UNKNOWN_TIME
        val classified = group.findings.map(classify)
        val (capped, live) = classified.partition { it.exclusion == null && learningCapped(it) }
        // The correlation rules raise classes, attach types and weight strong signals. They only
        // add weight and never touch a signal that does not count.
        val ruled = rules.apply(merger.merge(live, timeKnown))
        return ruled.map { VerdictSignal(it, strongWeight = rules.strongWeightOf(it)) } +
            merger.merge(capped, timeKnown).map { VerdictSignal(it, learningCapped = true) }
    }

    /**
     * The incident as the state holds it. The ID is the stored ID, or 0 before the first write. The
     * user verdict, review state and actions come from the store at each write; here they are the
     * ones of the previous state.
     */
    private fun build(incident: Tracked, evaluation: Evaluation): Incident {
        val previous = incident.last
        return Incident(
            id = IncidentId(incident.storeId),
            type = evaluation.typed.incidentType,
            verdict = incident.verdict,
            verdictBeforeGates = incident.beforeGates,
            sims = setOf(incident.sim),
            cells = incident.cells.toList(),
            startNs = incident.startNs,
            endNs = maxOf(incident.endNs, incident.startNs),
            startEpochMs = incident.startMs.coerceAtLeast(0L),
            endEpochMs = incident.endMs.coerceAtLeast(0L),
            open = incident.open,
            foldCount = incident.foldCount,
            signals = incident.findings.toList(),
            // Every fired gate is a "Could it be harmless?" line. The findings keep every evaluated gate.
            gatesApplied = evaluation.result.harmlessGates.toSet(),
            actionsTaken = previous?.actionsTaken.orEmpty(),
            userVerdict = previous?.userVerdict ?: UserVerdict.NONE,
            reviewed = previous?.reviewed ?: false,
        )
    }

    private fun prune(nowMs: Long) {
        val expired = tracked.values.filter { !it.open && nowMs - it.endMs > config.foldWindowMs }
        expired.forEach { tracked.remove(it.key) }
        if (tracked.size > config.maxTracked) {
            tracked.values.filter { !it.open }.sortedBy { it.endMs }
                .take(tracked.size - config.maxTracked)
                .forEach { tracked.remove(it.key) }
        }
        crashHistory.prune(nowMs)
    }

    private data class Evaluation(
        val signals: List<VerdictSignal>,
        val result: VerdictResult,
        val typed: TypedVerdict,
    )

    /**
     * One change to store: the incident [draft] of [target] (its ID and the stored user fields are
     * filled in at the write), or a whole stored incident when [target] is null (an orphan close).
     * [toEvent] makes the published event from the stored change; null publishes nothing.
     */
    private class Write(
        val target: Tracked?,
        val draft: Incident,
        val change: IncidentChange,
        val previous: Verdict?,
        val toEvent: ((IncidentUpdate) -> IncidentEvent)?,
    )

    /**
     * The writes of one call, in state order. Only the writer that holds the writer lock touches
     * [next], [failure] and [updates]; the caller reads them after its own commit.
     */
    private class Batch {
        val writes = ArrayList<Write>()
        var next = 0
        var failure: Exception? = null
        val updates = ArrayList<IncidentUpdate>()
    }

    /** The state of one incident in memory. */
    private class Tracked(val key: Long, val sim: SimSlot, val clusterKey: String?, firstGroup: FindingGroup) {
        /** The stored ID, or 0 before the first write. Only the writer sets it. */
        @Volatile
        var storeId: Long = 0L
        var verdict: Verdict = Verdict.INFO
        var beforeGates: Verdict = Verdict.INFO

        /** The evaluation that set [verdict]: the evidence that the incident shows. */
        var evidence: Evaluation? = null
        var foldCount: Int = 1

        /**
         * True once a medium or strong signal joined the incident. Until then it is an Info
         * incident: its verdict stays Info, whatever its signals and links are.
         */
        var alertLevel: Boolean = false
        var startNs: Long = firstGroup.firstNs
        var endNs: Long = firstGroup.lastNs
        var startMs: Long = firstGroup.firstEpochMs
        var endMs: Long = firstGroup.lastEpochMs
        var counted: List<CountedSignal> = emptyList()
        var last: Incident? = null
        val groupSignals = LinkedHashMap<Long, List<VerdictSignal>>()
        val openGroups = LinkedHashSet<Long>()
        val findings = LinkedHashSet<Finding>()
        val cells = LinkedHashSet<CellKey>()
        val history = ArrayList<VerdictChange>()

        /** Every counted signal key that this incident ever held. */
        private val keys = LinkedHashSet<String>()

        val open: Boolean get() = openGroups.isNotEmpty()

        /** The stored ID when known, else a negative key that no stored incident has. */
        fun mergeKey(): Long = storeId.takeIf { it != 0L } ?: -key

        /** The latest state with the stored ID when it is known. */
        fun current(): Incident? {
            val incident = last ?: return null
            val id = storeId
            return if (id != 0L && incident.id.value != id) incident.copy(id = IncidentId(id)) else incident
        }

        fun signature(): Set<String> = keys + counted.map { it.key }

        fun take(group: FindingGroup, signals: List<VerdictSignal>, maxFindings: Int) {
            if (!alertLevel && signals.any { isOpener(it) }) alertLevel = true
            keys += counted.map { it.key }
            groupSignals[group.id] = signals
            if (group.open) openGroups += group.id else openGroups -= group.id
            if (groupSignals.size > MAX_GROUPS_KEPT) compactClosedGroups()
            for (finding in group.findings) {
                if (findings.size < maxFindings) findings += finding
                finding.cellKey?.let { cells += it }
            }
            if (group.firstNs < startNs) startNs = group.firstNs
            if (group.lastNs > endNs) endNs = group.lastNs
            if (group.firstEpochMs < startMs) startMs = group.firstEpochMs
            if (group.lastEpochMs > endMs) endMs = group.lastEpochMs
        }

        /**
         * Merges the signals of every closed group into one entry, with one signal per count key
         * (and exclusion): the strongest, on a tie the earliest. An incident that keeps folding then
         * holds one entry per open group plus one merged entry, and each evaluation stays small.
         * The verdict does not change: the rule table counts each key once with its strongest class.
         */
        fun compactClosedGroups() {
            val closed = groupSignals.keys.filter { it != MERGED_GROUP && it !in openGroups }
            if (closed.isEmpty()) return
            val all = groupSignals[MERGED_GROUP].orEmpty() + closed.flatMap { groupSignals[it].orEmpty() }
            val best = LinkedHashMap<Triple<String, Boolean, Any?>, VerdictSignal>()
            for (candidate in all) {
                val key = Triple(candidate.countKey, candidate.learningCapped, candidate.signal.exclusion)
                val current = best[key]
                if (current == null || strongerThan(candidate, current)) best[key] = candidate
            }
            closed.forEach { groupSignals.remove(it) }
            groupSignals.remove(MERGED_GROUP)
            groupSignals[MERGED_GROUP] = best.values.toList()
        }

        fun addHistory(change: VerdictChange, max: Int) {
            history += change
            // Keep the opening entry and the latest ones.
            while (history.size > max) history.removeAt(1)
        }
    }

    internal companion object {
        /** The events that the shared flow buffers for slow subscribers. */
        const val EVENT_BUFFER = 256

        /** The stored events that may wait for a busy publisher before a caller also waits. */
        const val MAX_QUEUED_EVENTS = 1024

        /** The group entries one incident keeps before its closed groups are merged. */
        private const val MAX_GROUPS_KEPT = 16

        /** The entry that holds the merged signals of closed groups. Group IDs are never negative. */
        private const val MERGED_GROUP: Long = Long.MIN_VALUE

        private fun strongerThan(candidate: VerdictSignal, current: VerdictSignal): Boolean {
            val a = candidate.signal.signalClass.strength
            val b = current.signal.signalClass.strength
            return a > b || (a == b && candidate.signal.firstNs < current.signal.firstNs)
        }

        /** The most status pages that one status read takes from the store. */
        private const val MAX_STATUS_PAGES = 8

        /** The widest page of one status read, kept under the variable limit of one SQL statement. */
        private const val MAX_STATUS_PAGE_LIMIT = 20_000

        /** True when [signal] is strong or medium: it can open an alert-level incident. */
        private fun isOpener(signal: VerdictSignal): Boolean =
            signal.signal.signalClass == SignalClass.STRONG || signal.signal.signalClass == SignalClass.MEDIUM

        private fun maxVerdict(a: Verdict, b: Verdict): Verdict = if (b.code > a.code) b else a

        private fun Verdict.isAbove(other: Verdict): Boolean = code > other.code

        private fun saturatingInc(value: Int): Int = if (value == Int.MAX_VALUE) value else value + 1

        private fun latestMs(signal: CountedSignal): Long = signal.source.signal.members.maxOf { it.finding.tsEpochMs }
    }
}
