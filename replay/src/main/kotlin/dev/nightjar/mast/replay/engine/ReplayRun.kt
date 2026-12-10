package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.context.gates.ContextAnalyzerSource
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.EventHistories
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.freshOrNull
import dev.nightjar.mast.context.travel.ArrivalGate
import dev.nightjar.mast.context.travel.OnBoardGate
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.context.travel.TravelContext
import dev.nightjar.mast.context.twog.TwoGPresenceLearner
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.runtime.exec.DescriptorFindingLabels
import dev.nightjar.mast.detection.runtime.exec.DeviceEventRouting
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.PipelineOutput
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import dev.nightjar.mast.replay.pipeline.correlation.ContextGateStates
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationPipeline
import dev.nightjar.mast.replay.pipeline.correlation.PipelineConfig
import dev.nightjar.mast.replay.pipeline.detection.ContextGateChecker
import dev.nightjar.mast.replay.pipeline.detection.GatesContextSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.EnumMap
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One replay: the pipeline of the app over its own clock, stores and outputs.
 *
 * For each event, in source order:
 * 1. The virtual clock moves to the event time. On the way, the detection lanes get a timer tick
 *    every [SchedulerConfig.tickIntervalNs] and the correlator gets a tick every correlator period,
 *    in time order, so a timer ends at its own time and not at the next event.
 * 2. The call context of the replay takes the emergency call state of the event.
 * 3. The context stage fills the protection fields and updates the context records.
 * 4. The event history of the gate functions takes the event.
 * 5. The event goes to the lane of its SIM, a device-wide event to the device lane and then to
 *    the open SIM lanes that [DeviceEventRouting] names, as the detector scheduler routes it.
 * 6. The findings go to the witness log and to the correlator, which finishes the step before the
 *    next event.
 *
 * Time: the event clock restarts at each boot. When the boot changes, or the event time goes back
 * by more than [REORDER_TOLERANCE_NS], a new segment starts: a monitoring gap is replayed (every
 * analyzer forgets its state, the histories mark the time lost) and the later events are moved to
 * continue after the virtual clock. An event at most [REORDER_TOLERANCE_NS] older than the clock
 * runs at the current time and is counted late.
 *
 * Not thread-safe: one call of [execute] per instance.
 */
internal class ReplayRun(
    private val prepared: PreparedReplay,
    private val selection: ReplaySelection,
    private val config: SchedulerConfig,
    private val correlatorTickNs: Long,
) {
    private val clock = VirtualClock()
    private val dispatcher = StepDispatcher()
    private val handlerFailures = AtomicLong(0L)
    private val scope = CoroutineScope(
        SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, _ -> handlerFailures.incrementAndGet() },
    )

    private val slots = (0 until selection.simSlots).map { SimSlot(it) }
    private val records = ContextRecords(slots)
    private val stage = ContextEnrichmentStage(records)
    private val callContext = ReplayCallContext(selection.initialCallActivity)
    private val gates = ContextAnalyzerSource(records, EventHistories(slots), clock)
    private val witnesses = WitnessLog()

    // The travel context and the 2G presence learner, as the app wires them: the arrival and
    // on-board gates join the gate checks, and the learner sets the 2G state of each SIM record.
    private val positions = ReplayPositions()
    private val travel = TravelContext(records = records, positions = positions, timeline = null, wallMs = { clock.wallNow() })
    private val twoGRows = ReplayTwoGRecords()
    private val twoG = TwoGPresenceLearner(records, twoGRows, positions, clock)
    private var contextFailures = 0L
    private val provider = ContextGateProvider(records, witnesses, listOf(ArrivalGate(travel), OnBoardGate(travel)))
    private val contexts = GatesContextSource(gates, prepared.fields, prepared.table)
    private val factory = FindingFactory(
        labels = DescriptorFindingLabels(prepared.analyzers.map { it.descriptor }),
        gates = ContextGateChecker(provider),
    )
    private val healthSeq = AtomicLong(0L)
    private val lanes = TreeMap<Int, SimPipeline>()

    private val store = ReplayIncidentStore()
    private val health = ReplayHealth()
    private val intents = ReplayIntents(selection.maxIntents)
    private val correlator = CorrelationPipeline(
        store = store,
        load = { prepared.correlation },
        gateStates = ContextGateStates(provider, clock),
        intentPort = intents,
        health = health,
        elapsed = clock,
        wall = clock,
        // The replay gives the ticks itself, on the virtual clock. The pipeline's own loop never runs.
        config = PipelineConfig(selfTick = false),
    )

    private val findings = ArrayList<Finding>()
    private val findingsByAnalyzer = HashMap<String, Long>()
    private val undecodableSamples = ArrayList<String>()
    private var stats = ReplayStats()
    private val typeCounts = EnumMap<EventType, Long>(EventType::class.java)

    private var started = false
    private var offsetNs = 0L
    private var lastRawNs = 0L
    private var currentBoot: Int? = null
    private var nextDetectionTickNs = Long.MAX_VALUE
    private var nextCorrelatorTickNs = Long.MAX_VALUE
    private var truncated = false

    suspend fun execute(source: ReplaySource): ReplayResult {
        try {
            // The learner hears each incident change, as in the app: a day with an incident of
            // Suspicious or higher does not count as a normal 2G day.
            scope.launch {
                correlator.updates().collect { update ->
                    try {
                        twoG.onIncident(update)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                        contextFailures++
                    }
                }
            }
            correlator.start(scope)
            dispatcher.drain()
            if (!correlator.ready.value) prepared.problems.add("The correlator did not start; no incident was made.")
            // Lanes open on the first event of their SIM, as in the detector scheduler.
            if (prepared.analyzers.isEmpty()) prepared.problems.add("No analyzer runs in this replay.")
            try {
                source.inputs()
                    .takeWhile { input -> keepReading(input) }
                    .collect { input ->
                        currentCoroutineContext().ensureActive()
                        handle(input)
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ReplayException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                throw ReplayException("The replay failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
            if (started) advance(saturatingAdd(clock.nowNs, selection.tailNs))
            return result()
        } finally {
            scope.cancel()
            try {
                dispatcher.drain()
            } catch (_: ReplayException) {
                // The scope is cancelled; work that does not end is left behind with it.
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Input

    private fun keepReading(input: ReplayInput): Boolean {
        if (input !is ReplayInput.Event) return true
        if (stats.eventsRead < selection.maxEvents) return true
        truncated = true
        return false
    }

    private fun handle(input: ReplayInput) {
        when (input) {
            is ReplayInput.Event -> {
                stats = stats.copy(eventsRead = stats.eventsRead + 1)
                process(input.event, input.boot)
            }
            is ReplayInput.Undecodable -> {
                stats = stats.copy(eventsUndecodable = stats.eventsUndecodable + 1)
                if (undecodableSamples.size < MAX_UNDECODABLE_SAMPLES) undecodableSamples += input.reason
            }
            is ReplayInput.Gap -> {
                val sim = input.sim
                if (sim != null && selection.sims.isNotEmpty() && sim !in selection.sims) return
                stats = stats.copy(gaps = stats.gaps + 1)
                // A gap before the first event changes nothing: no state exists yet.
                if (started) feedGap(sim ?: SimSlot.DEVICE.index, MonitoringGap.Reason.REASON_UNSPECIFIED)
            }
        }
    }

    private fun process(raw: NormalizedEvent, boot: Int?) {
        if (raw.sim < SimSlot.DEVICE.index || raw.ts_elapsed_ns < 0L) {
            stats = stats.copy(eventsMalformed = stats.eventsMalformed + 1)
            return
        }
        if (raw.sim >= 0 && selection.sims.isNotEmpty() && raw.sim !in selection.sims) {
            stats = stats.copy(eventsFiltered = stats.eventsFiltered + 1)
            return
        }
        if (!started) {
            start(raw.ts_elapsed_ns)
        } else {
            val bootChanged = boot != null && currentBoot != null && boot != currentBoot
            val wentBack = raw.ts_elapsed_ns < saturatingSub(lastRawNs, REORDER_TOLERANCE_NS)
            if (bootChanged || wentBack) newSegment(raw.ts_elapsed_ns)
        }
        if (boot != null) currentBoot = boot
        lastRawNs = maxOf(lastRawNs, raw.ts_elapsed_ns)

        val at = saturatingAdd(raw.ts_elapsed_ns, offsetNs)
        if (at < clock.nowNs) stats = stats.copy(eventsLate = stats.eventsLate + 1)
        advance(maxOf(at, clock.nowNs))
        val event = if (at == raw.ts_elapsed_ns) raw else raw.copy(ts_elapsed_ns = at)
        clock.anchorWall(event.ts_wall_ms, clock.nowNs)
        stats = stats.copy(eventsReplayed = stats.eventsReplayed + 1)
        EventType.of(event)?.let { typeCounts.merge(it, 1L, Long::plus) }
        feed(event)
    }

    private fun start(firstNs: Long) {
        started = true
        clock.advanceTo(firstNs)
        lastRawNs = firstNs
        nextDetectionTickNs = saturatingAdd(firstNs, config.tickIntervalNs)
        nextCorrelatorTickNs = saturatingAdd(firstNs, correlatorTickNs)
        stats = stats.copy(firstNs = firstNs)
    }

    /** Starts a new segment for an event at [rawNs]: a gap, then the event clock continues after now. */
    private fun newSegment(rawNs: Long) {
        stats = stats.copy(segments = stats.segments + 1)
        feedGap(SimSlot.DEVICE.index, MonitoringGap.Reason.REASON_BOOT_GAP)
        gates.markHistoryLost()
        // Both values are 0 or more, so the difference cannot overflow.
        offsetNs = saturatingAdd(clock.nowNs, config.tickIntervalNs) - rawNs
        lastRawNs = rawNs
    }

    // ---------------------------------------------------------------------------------------------
    // Pipeline

    private fun feed(event: NormalizedEvent) {
        callContext.observe(event)
        val enriched = stage.process(event)
        gates.observe(enriched)
        positions.observe(enriched)
        // After the context records applied the event and before the analyzers see it, so a gate
        // of a finding of this event reads the travel and 2G state that the event made.
        correlate {
            guardedContext { travel.onEvent(enriched) }
            guardedContext { twoG.onEvent(enriched) }
        }
        route(enriched)
    }

    /** Runs one context step. A failure is counted and the replay goes on, as the app does. */
    private suspend fun guardedContext(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            contextFailures++
        }
    }

    /** Replays a monitoring gap of [sim] at the current virtual time. */
    private fun feedGap(sim: Int, reason: MonitoringGap.Reason) {
        val now = clock.nowNs
        feed(
            NormalizedEvent(
                ts_elapsed_ns = now,
                sim = sim,
                source = Source.SOURCE_APP,
                confidence = Confidence.CONFIDENCE_HIGH,
                backend = GAP_BACKEND,
                ts_wall_ms = clock.wallNow(),
                monitoring_gap = MonitoringGap(start_elapsed_ns = now, end_elapsed_ns = now, reason = reason),
            ),
        )
    }

    private fun route(event: NormalizedEvent) {
        val sim = event.sim
        val lane = lanes[sim] ?: openLane(sim)
        if (lane == null) {
            stats = stats.copy(noLane = stats.noLane + 1)
        } else {
            deliver(lane.onEvents(listOf(event)))
        }
        if (sim != SimSlot.DEVICE.index) return
        // A device-wide event also reaches the open SIM lanes that the scheduler gives it to, in SIM
        // order, after the device lane: every lane for a context event, every lane for a state fan-out
        // event (a state-only copy on every lane but the reporting one), one lane for any other.
        val open = lanes.keys.filter { it != SimSlot.DEVICE.index }.sorted()
        val typeName = DeviceEventRouting.typeNameOf(event)
        for (index in DeviceEventRouting.simLanesFor(typeName, open)) {
            val copy = DeviceEventRouting.isStateOnlyCopy(typeName, index, open)
            val stateOnly: Set<Long> = if (copy) setOf(event.seq) else emptySet()
            lanes[index]?.let { deliver(it.onEvents(listOf(event), stateOnly)) }
        }
    }

    private fun openLane(sim: Int): SimPipeline? {
        if (lanes.size >= config.maxSimLanes) return null
        val lane = SimPipeline(
            SimSlot(sim),
            config,
            factory,
            contexts,
            clock,
            clock,
            VirtualClock.FROZEN_CPU,
            healthSeq,
            callContext,
            deviceEventsKotlinOnly = true,
        )
        lane.updateActive(prepared.analyzers)
        lanes[sim] = lane
        return lane
    }

    private fun deliver(output: PipelineOutput) {
        if (output.health.isNotEmpty()) stats = stats.copy(healthEvents = stats.healthEvents + output.health.size)
        if (output.findings.isEmpty()) return
        for (finding in output.findings) {
            val key = "${finding.analyzerId}@${finding.analyzerVersion}"
            findingsByAnalyzer[key] = (findingsByAnalyzer[key] ?: 0L) + 1L
            if (findings.size < selection.maxFindings) {
                findings += finding
            } else {
                stats = stats.copy(findingsDropped = stats.findingsDropped + 1)
            }
            if (!finding.sim.isDevice) {
                val plmn = records.record(finding.sim)?.value?.servingPlmn.freshOrNull(finding.tsElapsedNs)
                witnesses.recordFinding(finding, plmn)
            }
        }
        val batch = output.findings
        correlate { correlator.submit(batch) }
    }

    /** Runs [block] on the correlator scope and lets every coroutine finish what it can. */
    private fun correlate(block: suspend () -> Unit) {
        val job = scope.launch { block() }
        dispatcher.drain()
        if (!job.isCompleted) throw ReplayException("The correlator did not finish a step.")
    }

    // ---------------------------------------------------------------------------------------------
    // Time

    /** Moves the virtual clock to [target], with every detection and correlator tick on the way. */
    private fun advance(target: Long) {
        nextDetectionTickNs = skipSilence(nextDetectionTickNs, config.tickIntervalNs, target)
        nextCorrelatorTickNs = skipSilence(nextCorrelatorTickNs, correlatorTickNs, target)
        while (true) {
            val next = minOf(nextDetectionTickNs, nextCorrelatorTickNs)
            if (next == Long.MAX_VALUE || next > target) break
            if (next == nextDetectionTickNs) {
                clock.advanceTo(next)
                for (lane in lanes.values.toList()) deliver(lane.onTick(next))
                stats = stats.copy(detectionTicks = stats.detectionTicks + 1)
                nextDetectionTickNs = following(next, config.tickIntervalNs)
            } else {
                clock.advanceTo(next)
                correlate {
                    // The app refreshes the travel context about once a minute; the replay does it
                    // on each correlator tick, before the tick reads the gate states.
                    guardedContext { travel.refresh(next) }
                    correlator.tick()
                }
                stats = stats.copy(correlatorTicks = stats.correlatorTicks + 1)
                nextCorrelatorTickNs = following(next, correlatorTickNs)
            }
        }
        clock.advanceTo(target)
    }

    /** The tick after [tick], or [Long.MAX_VALUE] when time cannot go further. */
    private fun following(tick: Long, interval: Long): Long {
        val next = saturatingAdd(tick, interval)
        return if (next <= tick) Long.MAX_VALUE else next
    }

    /**
     * Leaves out the ticks of a long silence before [target], so a gap of days costs at most
     * [MAX_CATCH_UP_TICKS] ticks. A timer due in the silence ends at the first tick after it.
     */
    private fun skipSilence(next: Long, interval: Long, target: Long): Long {
        if (next == Long.MAX_VALUE || target <= next) return next
        val steps = (target - next) / interval
        if (steps <= MAX_CATCH_UP_TICKS) return next
        val skipped = steps - MAX_CATCH_UP_TICKS
        stats = stats.copy(skippedTicks = stats.skippedTicks + skipped)
        // skipped * interval <= target - next, so the sum stays below target.
        return next + skipped * interval
    }

    // ---------------------------------------------------------------------------------------------
    // Result

    private fun result(): ReplayResult {
        val incidents = store.all().map { ReplayIncident(it) }
        val analyzers = prepared.analyzers.map {
            AnalyzerRun(it.id, it.descriptor.version, it.source, findingsByAnalyzer["${it.id}@${it.descriptor.version}"] ?: 0L)
        }
        val failures = synchronized(health.problems) { health.problems[CorrelationPipeline.REASON_STEP_FAILED] ?: 0L }
        stats = stats.copy(
            intentsDropped = intents.dropped,
            correlatorFailures = failures + handlerFailures.get(),
            truncated = truncated,
            lastNs = if (started) clock.nowNs else null,
            eventsByType = typeCounts.toMap(),
        )
        if (truncated) prepared.problems.add("The source has more than ${selection.maxEvents} events; the rest were not read.")
        if (contextFailures > 0L) prepared.problems.add("The travel or 2G context failed $contextFailures times.")
        if (twoGRows.evicted > 0L) prepared.problems.add("${twoGRows.evicted} learned 2G rows were dropped at the row limit.")
        if (undecodableSamples.isNotEmpty()) {
            prepared.problems.add("Records without a readable event, first ones: ${undecodableSamples.joinToString("; ")}")
        }
        synchronized(health.problems) {
            health.problems.filterKeys { it != CorrelationPipeline.REASON_STEP_FAILED }
                .forEach { (reason, count) -> prepared.problems.add("Correlator health $reason, $count times.") }
        }
        return ReplayResult(
            incidents = incidents,
            findings = findings.toList(),
            analyzers = analyzers,
            intents = intents.all(),
            stats = stats,
            problems = prepared.problems.toList(),
        )
    }

    companion object {
        /** An event this much older than the clock still belongs to the same segment. */
        const val REORDER_TOLERANCE_NS: Long = 1_000_000_000L

        /** The most ticks of one kind in one silence. */
        const val MAX_CATCH_UP_TICKS: Long = 100_000L

        private const val MAX_UNDECODABLE_SAMPLES = 5
        private const val GAP_BACKEND = "app"

        fun saturatingAdd(a: Long, b: Long): Long {
            val sum = a + b
            return if (((a xor sum) and (b xor sum)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else sum
        }

        fun saturatingSub(a: Long, b: Long): Long {
            val difference = a - b
            return if (((a xor b) and (a xor difference)) < 0) (if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE) else difference
        }
    }
}
