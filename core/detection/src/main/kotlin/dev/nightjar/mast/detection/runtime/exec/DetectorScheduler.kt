package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.runtime.checkpoint.LaneSnapshot
import dev.nightjar.mast.detection.runtime.checkpoint.LaneSnapshotSource
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.PipelineHealth
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Counters of the scheduler outside the SIM lanes.
 *
 * @property malformedSim events with a SIM index below -1.
 * @property noLane events for a new SIM index when [SchedulerConfig.maxSimLanes] lanes exist.
 * @property laneOverflow events that a full SIM input queue dropped.
 * @property sinkFailures finding lists that the sink refused with an exception. Those findings
 *   are lost and counted here.
 * @property healthNotPublished health events that the bus did not take.
 * @property restoreFailures lane restores that threw. Those lanes started fresh.
 * @property statesRejected saved analyzer states that a lane did not accept, for example a corrupt
 *   state or a state of an analyzer that is not active. Those analyzers started fresh.
 */
data class SchedulerStats(
    val malformedSim: Long = 0,
    val noLane: Long = 0,
    val laneOverflow: Long = 0,
    val sinkFailures: Long = 0,
    val healthNotPublished: Long = 0,
    val restoreFailures: Long = 0,
    val statesRejected: Long = 0,
)

/**
 * Runs the analyzers over the event bus: one lane per SIM, activation by capability, budgets and
 * health.
 *
 * - Activation: [activationInputs] gives the capability registry map, the reachable event
 *   confidence and the enable overrides. Each new value re-evaluates [ActivationPlanner], and
 *   [activation] shows the result with the reason for each analyzer that does not run. Until the
 *   first value no analyzer runs, because nothing is known.
 * - Order: one collector takes the bus events and puts each one in the bounded input queue of
 *   its SIM lane. Each lane runs in one coroutine on the dispatcher that [simDispatcher] gives
 *   for its SIM index (-1 for device-wide), so the events of one SIM are handled one at a time,
 *   in bus order. A full lane queue drops the new event and counts it, so the bus never waits for
 *   an analyzer. The first drop after the queue had space makes one health event. The first
 *   event that the queue takes after a drop is marked: the lane handles the events from before
 *   the gap, then forgets every analyzer state ([SimPipeline.resetAll]) just before that event.
 * - A device-wide event (SIM index -1) goes to the device lane and then to every SIM lane that is
 *   open, in SIM order, so SIM analyzers see device state such as emergency and monitoring gaps.
 *   A SIM lane that opens later did not see the earlier device events: it starts with the device
 *   state unknown.
 * - A lane takes up to [SchedulerConfig.maxBatch] queued events as one batch, gives timer ticks
 *   when an analyzer deadline comes ([SimPipeline.nextDeadlineNs], no fixed tick: with no
 *   deadline only an event wakes the lane), and runs the throttled work when it has time. See
 *   [SimPipeline] for budgets, throttling and failures.
 * - Findings go to [sink] in order per SIM. Health events go to the bus with
 *   [EventBus.tryPublish], which never waits.
 *
 * The scheduler reads capability IDs and event type names only. It never knows a backend.
 *
 * - Checkpoints: when a lane first has active analyzers, it asks [restore] for its saved states
 *   and imports them before its first event, so a machine continues after an app restart. A
 *   restore that throws, or a state that the lane does not accept, is counted in [stats] and that
 *   lane or analyzer starts fresh; the lane never waits for it again. [snapshot] reads the states
 *   of every lane for a save. A checkpoint is machine state and is dropped after a restart of the
 *   phone, after 10 minutes or after a lane reset. The long-lived history of an analyzer is saved apart
 *   from it and is part of the states that [restore] gives, so only a state that has no checkpoint gets
 *   its history alone.
 *
 * @param simDispatcher the dispatcher of each SIM lane, by SIM index. Production gives one
 *   single-threaded dispatcher per SIM. Tests give a test dispatcher. [snapshot] runs on the same
 *   dispatcher, so it must be single-threaded.
 * @param restore gives the saved states of a lane, by analyzer ID, or null for no checkpoints.
 * @param callContext tells the lanes whether an emergency call is active. A lane drops the findings
 *   of a rule that is quiet during an emergency call. The default is never in a call.
 */
class DetectorScheduler(
    private val bus: EventBus,
    analyzers: List<CompiledAnalyzer>,
    private val activationInputs: Flow<ActivationInputs>,
    private val contexts: AnalyzerContextSource,
    private val sink: FindingSink,
    private val simDispatcher: (simIndex: Int) -> CoroutineDispatcher,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
    private val cpuClock: ThreadCpuClock,
    private val config: SchedulerConfig = SchedulerConfig(),
    private val factory: FindingFactory = FindingFactory(),
    private val restore: (suspend (simIndex: Int) -> Map<String, AnalyzerState>)? = null,
    private val callContext: CallContext = CallContext.NONE,
) : LaneSnapshotSource {
    private val analyzers: List<CompiledAnalyzer> = analyzers.toList()

    /**
     * One queued event. [resetBefore] is true for the first event that the queue took after it
     * dropped events: the lane forgets every analyzer state just before it, at the gap. [wake] is
     * true for a registration change of another SIM: the lane does not hand it to its analyzers, it
     * only runs one tick, so an analyzer that reads the other SIM (the reach check of the jamming
     * analyzer) looks again.
     */
    private class Item(val event: NormalizedEvent, val resetBefore: Boolean, val wake: Boolean = false)

    private class Lane(val pipeline: SimPipeline, val queue: Channel<Item>) {
        // True while the queue drops events, so only the first drop of a run makes a health event.
        // Only the collector coroutine reads and writes it.
        var overflowing: Boolean = false

        // True after a drop until the queue takes an event again, which then carries the reset.
        // Only the collector coroutine reads and writes it.
        var resetPending: Boolean = false

        // True until the lane imported its saved states. Only the lane coroutine reads and writes it.
        var restorePending: Boolean = true

        // The highest event sequence number the lane handled. The lane writes it; snapshots read it.
        @Volatile var lastSeq: Long? = null
    }

    private val mutableActivation =
        MutableStateFlow(ActivationPlanner.evaluate(this.analyzers, ActivationInputs.NOTHING_KNOWN))
    private val mutableLaneStats = MutableStateFlow<Map<Int, SimLaneStats>>(emptyMap())
    private val mutableStats = MutableStateFlow(SchedulerStats())
    private val lanes = ConcurrentHashMap<Int, Lane>()
    private val healthSeq = AtomicLong(0L)

    /**
     * Holds one mark that a lane saw a change of the serving cell, the network type or the
     * registration since the checkpoint loop looked last.
     */
    private val changedMarks = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    override val changes: Flow<Unit> = changedMarks.receiveAsFlow()

    /** The activation of every analyzer, with the reason for each one that does not run. */
    val activation: StateFlow<ActivationReport> = mutableActivation.asStateFlow()

    /** The counters of each SIM lane, by SIM index. Each lane updates its entry after its work. */
    val laneStats: StateFlow<Map<Int, SimLaneStats>> = mutableLaneStats.asStateFlow()

    /** The counters outside the lanes. */
    val stats: StateFlow<SchedulerStats> = mutableStats.asStateFlow()

    /**
     * Starts the scheduler in [scope] and returns its job. Cancel the job or the scope to stop it.
     * Call it one time.
     */
    fun start(scope: CoroutineScope): Job = scope.launch {
        // The lanes are children of this job, so cancelling the job stops them too.
        val owner: CoroutineScope = this
        launch {
            activationInputs.collect { inputs ->
                mutableActivation.value = ActivationPlanner.evaluate(analyzers, inputs)
            }
        }
        bus.events(EventFilter.ALL).collect { event -> route(event, owner) }
    }

    private fun route(event: NormalizedEvent, scope: CoroutineScope) {
        val simIndex = event.sim
        if (simIndex < SimSlot.DEVICE.index) {
            mutableStats.update { it.copy(malformedSim = saturatingAdd(it.malformedSim, 1)) }
            return
        }
        val lane = lanes[simIndex] ?: openLane(simIndex, scope)
        if (lane == null) {
            mutableStats.update { it.copy(noLane = saturatingAdd(it.noLane, 1)) }
        } else {
            offer(lane, simIndex, event)
        }
        if (event.registration_state != null && simIndex != SimSlot.DEVICE.index) {
            // The registration of this SIM is read by the lanes of the lower SIM indexes: wake them.
            for (lowerLane in lanes.keys.filter { it != SimSlot.DEVICE.index && it < simIndex }.sorted()) {
                lanes[lowerLane]?.let { offer(it, lowerLane, event, wake = true) }
            }
        }
        if (simIndex != SimSlot.DEVICE.index) return
        // A device-wide event also reaches every open SIM lane, in SIM order, after the device
        // lane. It never opens a SIM lane.
        for (simLane in lanes.keys.filter { it != SimSlot.DEVICE.index }.sorted()) {
            lanes[simLane]?.let { offer(it, simLane, event) }
        }
    }

    private fun offer(lane: Lane, simIndex: Int, event: NormalizedEvent, wake: Boolean = false) {
        // A wake that does not fit is not a lost event: the lane has queued work and ticks anyway.
        if (wake) {
            lane.queue.trySend(Item(event, resetBefore = false, wake = true))
            return
        }
        if (lane.queue.trySend(Item(event, lane.resetPending)).isSuccess) {
            lane.overflowing = false
            lane.resetPending = false
            return
        }
        lane.resetPending = true
        mutableStats.update { it.copy(laneOverflow = saturatingAdd(it.laneOverflow, 1)) }
        if (!lane.overflowing) {
            lane.overflowing = true
            publishHealth(
                analyzerHealthEvent(
                    healthSeq.incrementAndGet(),
                    clock.elapsedNanos(),
                    wallClock.nowMillis(),
                    simIndex,
                    LANE_COMPONENT,
                    PipelineHealth.State.STATE_DEGRADED,
                    DETAIL_LANE_FULL,
                ),
            )
        }
    }

    // Only the collector coroutine opens lanes, so the size check and the insert do not race.
    private fun openLane(simIndex: Int, scope: CoroutineScope): Lane? {
        if (lanes.size >= config.maxSimLanes) return null
        val pipeline = SimPipeline(SimSlot(simIndex), config, factory, contexts, clock, wallClock, cpuClock, healthSeq, callContext)
        val lane = Lane(pipeline, Channel(config.simQueueCapacity))
        lanes[simIndex] = lane
        scope.launch(simDispatcher(simIndex)) { runLane(simIndex, lane) }
        return lane
    }

    private suspend fun runLane(simIndex: Int, lane: Lane) {
        val pipeline = lane.pipeline
        var activeReport: ActivationReport? = null
        val context = currentCoroutineContext()

        // Takes the latest activation before each piece of work, also after a wait for an event.
        suspend fun syncActive() {
            val report = mutableActivation.value
            if (report !== activeReport) {
                activeReport = report
                pipeline.updateActive(analyzers.filter { it.id in report.activeIds })
                if (lane.restorePending && report.activeIds.isNotEmpty()) restoreLane(simIndex, lane)
            }
        }

        val watch = CheckpointWatch()
        while (context.isActive) {
            syncActive()
            val first = lane.queue.tryReceive().getOrNull()
                ?: if (pipeline.hasThrottledWork()) {
                    null
                } else {
                    // Wait for an event. With an analyzer deadline, wait at most until it is due.
                    // With no deadline, only an event wakes the lane.
                    val deadlineNs = pipeline.nextDeadlineNs()
                    val received = if (deadlineNs == null) {
                        lane.queue.receiveCatching()
                    } else {
                        val waitMs = (saturatingSub(deadlineNs, clock.elapsedNanos()) / SchedulerConfig.NANOS_PER_MILLI)
                            .coerceAtLeast(1L)
                        withTimeoutOrNull(waitMs) { lane.queue.receiveCatching() }
                    }
                    if (received != null && received.isClosed) return
                    received?.getOrNull()
                }
            var worked = false
            var woken = false
            syncActive()
            if (first != null) {
                val batch = ArrayList<NormalizedEvent>(config.maxBatch)
                var item: Item? = first
                var taken = 0
                while (item != null) {
                    // Events were dropped just before this one: handle the events from before the
                    // gap, then forget every state, so no machine continues over the gap.
                    if (item.resetBefore) {
                        if (batch.isNotEmpty()) deliver(pipeline.onEvents(batch))
                        batch.clear()
                        pipeline.resetAll()
                    }
                    if (item.wake) woken = true else batch += item.event
                    taken++
                    item = if (taken < config.maxBatch) lane.queue.tryReceive().getOrNull() else null
                }
                if (batch.isNotEmpty()) {
                    deliver(pipeline.onEvents(batch))
                    lane.lastSeq = maxOf(lane.lastSeq ?: Long.MIN_VALUE, batch.maxOf { it.seq })
                    // A checkpoint follows a real change of the serving cell, the network type or the
                    // registration state, not each report of the same value. It never follows a timer.
                    if (batch.count { watch.changes(it) } > 0) changedMarks.trySend(Unit)
                }
                worked = true
            } else if (pipeline.hasThrottledWork()) {
                deliver(pipeline.runThrottled(config.throttledStepsPerBatch))
                worked = true
            }
            // A tick runs only when an analyzer deadline has come.
            val now = clock.elapsedNanos()
            val due = pipeline.nextDeadlineNs()
            if (woken || (due != null && due <= now)) {
                deliver(pipeline.onTick(now))
                worked = true
            }
            if (worked) {
                val laneStats = pipeline.stats()
                mutableLaneStats.update { it + (simIndex to laneStats) }
                // A busy lane does not wait for events, so let other coroutines of the dispatcher run.
                yield()
            }
        }
    }

    /** Imports the saved states of [lane] one time. A failure gives the lane a fresh start. */
    private suspend fun restoreLane(simIndex: Int, lane: Lane) {
        lane.restorePending = false
        val source = restore ?: return
        val saved = try {
            source(simIndex)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutableStats.update { it.copy(restoreFailures = saturatingAdd(it.restoreFailures, 1)) }
            return
        }
        if (saved.isEmpty()) return
        val rejected = try {
            lane.pipeline.importStates(saved).count { !it.value }
        } catch (_: RuntimeException) {
            // A state that breaks the import leaves the lane in an unknown state: start it fresh.
            lane.pipeline.resetAll()
            saved.size
        }
        if (rejected > 0) {
            mutableStats.update { it.copy(statesRejected = saturatingAdd(it.statesRejected, rejected.toLong())) }
        }
    }

    /**
     * The analyzer states of every open lane, for a checkpoint. Each lane is read on its own
     * dispatcher, between two pieces of its work, so a read never sees half a step.
     */
    override suspend fun snapshot(): Collection<LaneSnapshot> {
        val activeIds = mutableActivation.value.activeIds.toSet()
        return lanes.entries.sortedBy { it.key }.map { (simIndex, lane) ->
            val states = withContext(simDispatcher(simIndex)) { lane.pipeline.exportStates() }
            LaneSnapshot(simIndex, states, activeIds, lane.lastSeq)
        }
    }

    private suspend fun deliver(output: PipelineOutput) {
        if (output.isEmpty) return
        output.health.forEach(::publishHealth)
        if (output.findings.isEmpty()) return
        try {
            sink.accept(output.findings)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutableStats.update { it.copy(sinkFailures = saturatingAdd(it.sinkFailures, 1)) }
        }
    }

    private fun publishHealth(event: NormalizedEvent) {
        val taken = try {
            bus.tryPublish(event)
        } catch (e: IllegalStateException) {
            false
        }
        if (!taken) mutableStats.update { it.copy(healthNotPublished = saturatingAdd(it.healthNotPublished, 1)) }
    }

    /**
     * Remembers the serving cell, the network type and the registration state that one lane saw last,
     * so that [changes] is true only for a real change of one of them. Only the lane coroutine uses it.
     */
    private class CheckpointWatch {
        private var cell: Any? = null
        private var netType: Any? = null
        private var registration: Any? = null

        fun changes(event: NormalizedEvent): Boolean {
            var changed = false
            event.cell_observed?.takeIf { it.serving }?.let {
                if (it.cell != cell) {
                    cell = it.cell
                    changed = true
                }
            }
            event.net_type_changed?.let {
                if (it.to_net_type != netType) {
                    netType = it.to_net_type
                    changed = true
                }
            }
            event.registration_state?.let {
                val now = it.state to it.net_type
                if (now != registration) {
                    registration = now
                    changed = true
                }
            }
            return changed
        }
    }

    companion object {
        /** The health component ID of a SIM lane input queue. */
        const val LANE_COMPONENT: String = "analyzer_lane"

        /** The health detail code of a SIM lane input queue that overflowed. */
        const val DETAIL_LANE_FULL: String = "lane_queue_full"
    }
}
