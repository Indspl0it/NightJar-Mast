package dev.nightjar.mast.replay.pipeline.correlation

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.group.FindingGroup
import dev.nightjar.mast.correlation.group.IncidentGrouper
import dev.nightjar.mast.correlation.group.ServingFixSource
import dev.nightjar.mast.correlation.group.TowerClusterer
import dev.nightjar.mast.correlation.incident.IncidentEvent
import dev.nightjar.mast.correlation.incident.IncidentManager
import dev.nightjar.mast.correlation.incident.StatusVerdict
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.learning.LearningCapper
import dev.nightjar.mast.correlation.learning.LearningTracker
import dev.nightjar.mast.correlation.notify.IntentPolicy
import dev.nightjar.mast.correlation.notify.NotificationIntent
import dev.nightjar.mast.correlation.rules.RuleSet
import dev.nightjar.mast.correlation.signal.DescriptorLookup
import dev.nightjar.mast.correlation.signal.SignalClassifier
import dev.nightjar.mast.correlation.types.IncidentTypeCard
import dev.nightjar.mast.correlation.types.IncidentTypeSelector
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import dev.nightjar.mast.core.api.service.detection.FindingSink as CorrelatorSink

/**
 * What the pipeline loads once at start: the analyzer descriptors, the incident-type cards and the
 * correlation rules.
 */
data class CorrelationInputs(
    val descriptors: DescriptorLookup,
    val cards: List<IncidentTypeCard>,
    /** Why something could not be loaded, or null when everything loaded. */
    val problem: String? = null,
    /** The correlation rules. A rule only adds weight, so no rules never makes a false alarm. */
    val rules: RuleSet = RuleSet(emptyList()),
)

/** Gives the current gate states for the SIM slots that have open incidents. */
fun interface GateStateSource {
    /** Emits when a gate answer may have changed, so the pipeline reads the states again. Default: never. */
    fun changes(): Flow<Unit> = emptyFlow()

    /**
     * The gate states that hold on every slot of [sims]. A gate whose state differs between the
     * slots or is not known is left out, so the results recorded on the findings stay in force.
     */
    fun states(sims: Set<SimSlot>): Map<GateId, Boolean>
}

/** Hands a notification intent to the alert pipeline. */
fun interface NotificationIntentPort {
    suspend fun deliver(intent: NotificationIntent)
}

/**
 * Limits and periods of [CorrelationPipeline].
 *
 * @property queueCapacity the findings that can wait for the correlator. A full queue makes the
 *   producer wait, so no finding is lost.
 * @property selfTick true when the pipeline runs [CorrelationPipeline.tick] by itself: at once after
 *   an event (a finding, an incident change, a gate change), and at the known time when the first
 *   group becomes idle or a closed incident leaves the status window. There is no periodic run and
 *   no settle wait: the wake signal is conflated, so the events of a burst share one run. False when
 *   the caller runs the ticks itself, as the replay does on its virtual clock.
 * @property maxPendingIntents the intents kept while no alert pipeline is bound, or while its
 *   delivery fails. The oldest is dropped (and counted) when the list is full.
 * @property maxDeliveryAttempts the failed deliveries after which a kept intent is dropped.
 */
data class PipelineConfig(
    val queueCapacity: Int = 256,
    val selfTick: Boolean = true,
    val maxPendingIntents: Int = 64,
    val maxDeliveryAttempts: Int = 5,
) {
    init {
        require(queueCapacity > 0) { "The queue holds at least one batch: $queueCapacity" }
        require(maxPendingIntents > 0) { "At least one intent is kept: $maxPendingIntents" }
        require(maxDeliveryAttempts > 0) { "At least one delivery is tried: $maxDeliveryAttempts" }
    }
}

/**
 * The correlator pipeline of the app: findings in, incidents, status and intents out.
 *
 * Flow:
 * 1. [submit] queues the findings of the detector scheduler.
 * 2. [start] loads the descriptors and cards, then takes each finding through the grouper and the
 *    incident manager, which classifies, applies the learning cap, decides the verdict and stores
 *    the incident.
 * 3. A tick closes idle groups, feeds the gate states of the slots with open incidents to the
 *    manager and computes the status again.
 * 4. Every incident change goes to [changes] and [updates] and to the intent policy. Intents go
 *    to the alert port when one is bound. Otherwise they are kept (at most
 *    [PipelineConfig.maxPendingIntents]) and Health says that alerts are not connected.
 *
 * The grouper and the manager run under one lock, so a group is never seen closed before its last
 * update. An error on one finding is reported to Health and the next finding goes on.
 */
@Suppress("TooManyFunctions", "LongParameterList")
class CorrelationPipeline(
    private val store: IncidentStore,
    private val load: suspend () -> CorrelationInputs,
    private val gateStates: GateStateSource?,
    private val intentPort: NotificationIntentPort?,
    private val health: HealthRegistry?,
    private val elapsed: ElapsedClock,
    private val wall: WallClock,
    private val servingFixes: ServingFixSource = ServingFixSource { emptyList() },
    private val config: PipelineConfig = PipelineConfig(),
    /**
     * Gives the learned baselines that the analyzers read. The learning cap reads the state of each
     * rate finding's baseline from them. The pipeline calls it once at start, on its own coroutine
     * and outside every lock, so building the baseline engine never runs under the incident lock.
     * Null (the replay, which has no baseline engine) caps every rate-based finding at Info.
     */
    private val baselines: (() -> BaselineQuery)? = null,
) : IncidentFeed, IncidentStream, CorrelatorSink {

    // The heads-up limit runs on the time since boot: a wall clock jump never removes it.
    private val policy = IntentPolicy(wall, limitClock = { elapsed.elapsedNanos() / NANOS_PER_MS })
    private val queue = Channel<List<Finding>>(config.queueCapacity)
    private val work = Mutex()
    private val started = AtomicBoolean(false)
    private val relay = MutableSharedFlow<IncidentUpdate>(extraBufferCapacity = RELAY_BUFFER)
    private val readyState = MutableStateFlow(false)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val openState = MutableStateFlow<List<Incident>>(emptyList())
    private val worstState = MutableStateFlow<Verdict?>(null)
    private val pending = ArrayDeque<Pending>()
    private val pendingLock = Any()
    private val droppedIntentCount = AtomicLong(0L)

    // One delivery run at a time, so the intents reach the alert port in order.
    private val delivery = Mutex()
    private val alertFailed = AtomicBoolean(false)

    // Set by requestTick: the next tick computes the status again.
    private val statusRequested = AtomicBoolean(false)

    @Volatile
    private var loadProblem: String? = null

    // Why the baselines could not be made, or null. Health keeps it like a load problem.
    @Volatile
    private var baselineProblem: String? = null

    @Volatile
    private var manager: IncidentManager? = null

    @Volatile
    private var grouper: IncidentGrouper? = null

    override val ready: StateFlow<Boolean> = readyState.asStateFlow()
    override val open: StateFlow<List<Incident>> = openState.asStateFlow()
    override val worstOpen24h: StateFlow<Verdict?> = worstState.asStateFlow()

    override fun changes(): Flow<IncidentUpdate> = relay.asSharedFlow()

    override fun updates(): Flow<IncidentUpdate> = relay.asSharedFlow()

    override suspend fun submit(findings: List<Finding>) {
        if (findings.isEmpty()) return
        queue.send(findings)
    }

    /** The intents kept while no alert pipeline is bound, oldest first. */
    fun pendingIntents(): List<NotificationIntent> = synchronized(pendingLock) { pending.map { it.intent } }

    /** Starts the pipeline in [scope]. A second call does nothing and returns null. */
    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            val inputs = loadInputs()
            val built = build(inputs, resolveBaselines())
            manager = built
            // Subscribe before the first finding, so no change is missed.
            launch(start = CoroutineStart.UNDISPATCHED) { built.events().collect { onEvent(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) {
                built.status.collect { worstState.value = worstOf(it.verdict) }
            }
            // Incidents that were open when the process stopped can never close: close them first.
            guarded { built.closeOrphans().forEach { relay.emit(it) } }
            launch {
                store.observeOpen().collect {
                    openState.value = it
                    wake.trySend(Unit)
                }
            }
            gateStates?.let { source -> launch { source.changes().collect { wake.trySend(Unit) } } }
            if (config.selfTick) launch { tickLoop() }
            guarded { built.refreshStatus() }
            readyState.value = true
            loadProblem = inputs.problem ?: baselineProblem
            reportHealth(loadProblem)
            for (findings in queue) {
                for (finding in findings) guarded { process(finding) }
            }
        }
    }

    /**
     * One tick: close idle groups, feed the gate states, and compute the status again when it may
     * have changed without an incident change.
     *
     * The status reads the store (24 h of incidents), so the tick reads it only when the status can
     * have changed by itself: a closed incident left the 24 h window ([IncidentManager.statusDue]),
     * or a caller asked for it with [requestTick] (for example on resume, after a review). Every
     * incident change already computes the status (closing idle groups and a changed gate state run
     * through the manager), so a tick after a finding reads no store.
     */
    suspend fun tick() {
        val current = manager ?: return
        val groups = grouper ?: return
        work.withLock {
            val closed = groups.closeIdle()
            if (closed.isNotEmpty()) current.onGroups(closed)
            val source = gateStates
            if (source != null) {
                val sims = current.trackedIncidents()
                    .filter { it.open }
                    .flatMapTo(LinkedHashSet()) { incident -> incident.sims.filterNot { it.isDevice } }
                current.onGateStates(if (sims.isEmpty()) emptyMap() else source.states(sims))
            }
        }
        if (statusRequested.getAndSet(false) || current.statusDue()) current.refreshStatus()
        retryPending()
    }

    /**
     * Asks for a run of [tick] soon, with the status computed again. For example when the alert
     * pipeline binds and kept intents can go, or when the app resumes after the user reviewed incidents.
     */
    fun requestTick() {
        statusRequested.set(true)
        wake.trySend(Unit)
    }

    /**
     * Runs [tick] after an event, and at the next known time: when the first group becomes idle, or
     * a closed incident leaves the status window. With no event and no known time it waits.
     *
     * An event runs the tick at once. The wake channel is conflated, so the events that arrive while
     * a tick runs share the next run; a wake left over after that run is dropped, because the run
     * already saw its state.
     */
    private suspend fun tickLoop() {
        while (currentCoroutineContext().isActive) {
            guarded { tick() }
            val nextMs = listOfNotNull(grouper?.nextCloseInMs(), manager?.nextStatusChangeInMs()).minOrNull()
            if (nextMs == null) wake.receive() else withTimeoutOrNull(nextMs) { wake.receive() }
            wake.tryReceive()
        }
    }

    private suspend fun process(finding: Finding) {
        val current = manager ?: return
        val groups = grouper ?: return
        try {
            work.withLock {
                val update = groups.accept(finding)
                val snapshots = ArrayList<FindingGroup>(update.closed.size + 1)
                // Other groups that closed in this step come first; the group of the finding last,
                // so its latest state wins.
                update.closed.filter { it.id != update.group.id }.forEach { snapshots += it }
                snapshots += update.group
                current.onGroups(snapshots)
            }
        } finally {
            // After the finding is in, also when its store write failed: the grouper already holds
            // its group, so the tick must see it to learn the next idle time and close it.
            wake.trySend(Unit)
        }
    }

    private suspend fun loadInputs(): CorrelationInputs = try {
        load()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Unknown analyzers never raise a verdict, so an empty lookup keeps every finding but
        // never makes a false alarm. Health tells the user that the correlator is degraded.
        CorrelationInputs(DescriptorLookup { _, _ -> null }, emptyList(), REASON_LOAD_FAILED)
    }

    /**
     * The baselines, or null when there are none or they cannot be made. Without them every
     * rate-based finding stays capped, which never makes a false alarm; Health says why.
     */
    private fun resolveBaselines(): BaselineQuery? {
        val provider = baselines ?: return null
        return try {
            provider()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            baselineProblem = REASON_BASELINES_FAILED
            null
        }
    }

    private fun build(inputs: CorrelationInputs, query: BaselineQuery?): IncidentManager {
        val classifier = SignalClassifier(inputs.descriptors)
        // The capper reads the learning state of each rate finding's baseline when the finding
        // arrives. With no baselines (the replay) every rate-based finding stays capped at Info:
        // a rate with no learned normal never raises a verdict.
        val capper = LearningCapper(LearningTracker(), inputs.descriptors, query)
        grouper = IncidentGrouper(TowerClusterer(servingFixes), elapsed)
        return IncidentManager(
            store = store,
            selector = IncidentTypeSelector(inputs.cards),
            classify = classifier::classify,
            clock = wall,
            learningCapped = { capper.apply(it).capped },
            rules = inputs.rules,
            // A replay gives the same result on every machine: the day on which an Info incident
            // folds uses a fixed UTC zone here. The live app keeps the zone of the phone.
            zone = { ZoneOffset.UTC },
        )
    }

    private suspend fun onEvent(event: IncidentEvent) {
        relay.emit(event.update)
        for (intent in policy.onEvent(event)) deliver(intent)
    }

    private suspend fun deliver(intent: NotificationIntent) {
        val port = intentPort
        if (port == null) {
            park(Pending(intent, attempts = 0))
            return
        }
        delivery.withLock {
            // Older intents wait: the new one goes behind them, so the alert pipeline sees the order.
            if (synchronized(pendingLock) { pending.isNotEmpty() }) {
                park(Pending(intent, attempts = 0))
                retryLocked(port)
            } else if (!tryDeliver(port, intent)) {
                park(Pending(intent, attempts = 1))
            }
        }
    }

    /**
     * Hands the kept intents to the alert port again, oldest first. An intent that fails again stays
     * kept until it failed [PipelineConfig.maxDeliveryAttempts] times; then it is dropped and counted.
     * The first failure stops the run, so the order of the intents stays the same. The tick calls it, so a
     * failed delivery is tried again at the next event, or at a call of [requestTick].
     */
    suspend fun retryPending() {
        val port = intentPort ?: return
        delivery.withLock { retryLocked(port) }
    }

    private suspend fun retryLocked(port: NotificationIntentPort) {
        while (true) {
            val next = synchronized(pendingLock) { pending.removeFirstOrNull() } ?: return
            if (tryDeliver(port, next.intent)) continue
            val failed = next.copy(attempts = next.attempts + 1)
            if (failed.attempts >= config.maxDeliveryAttempts) {
                droppedIntentCount.incrementAndGet()
                continue
            }
            synchronized(pendingLock) { pending.addFirst(failed) }
            return
        }
    }

    /** The kept intents that were dropped after too many failed deliveries or a full list. */
    fun droppedIntents(): Long = droppedIntentCount.get()

    private suspend fun tryDeliver(port: NotificationIntentPort, intent: NotificationIntent): Boolean = try {
        port.deliver(intent)
        // The alert pipeline works again: Health goes back to the state of the load.
        if (alertFailed.getAndSet(false)) reportHealth(loadProblem)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        alertFailed.set(true)
        report(SourceState.DEGRADED, REASON_ALERT_FAILED)
        false
    }

    private fun park(entry: Pending) {
        synchronized(pendingLock) {
            pending.addLast(entry)
            while (pending.size > config.maxPendingIntents) {
                pending.removeFirst()
                droppedIntentCount.incrementAndGet()
            }
        }
    }

    private data class Pending(val intent: NotificationIntent, val attempts: Int)

    private fun reportHealth(problem: String?) {
        when {
            problem != null -> report(SourceState.DEGRADED, problem)
            intentPort == null -> report(SourceState.DEGRADED, REASON_ALERTS_UNBOUND)
            else -> report(SourceState.LIVE, null)
        }
    }

    private fun report(state: SourceState, reason: String?) {
        health?.report(COMPONENT, PipelineHealth(state, reason, lastDataMs = wall.nowMs().takeIf { it >= 0 }))
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report(SourceState.DEGRADED, REASON_STEP_FAILED)
        }
    }

    companion object {
        /** The Health component ID of the correlator. */
        const val COMPONENT: String = "correlator"

        const val REASON_LOAD_FAILED: String = "correlator_load_failed"
        const val REASON_ALERTS_UNBOUND: String = "correlator_alerts_not_connected"
        const val REASON_ALERT_FAILED: String = "correlator_alert_delivery_failed"
        const val REASON_STEP_FAILED: String = "correlator_step_failed"
        const val REASON_BASELINES_FAILED: String = "correlator_baselines_failed"

        private const val RELAY_BUFFER = 256
        private const val NANOS_PER_MS = 1_000_000L

        /** The verdict for the incident feed: null when all clear. */
        fun worstOf(status: StatusVerdict): Verdict? = when (status) {
            StatusVerdict.ALL_CLEAR -> null
            StatusVerdict.WORTH_A_LOOK -> Verdict.WORTH_A_LOOK
            StatusVerdict.LIKELY_ATTACK -> Verdict.LIKELY_ATTACK
        }
    }
}
