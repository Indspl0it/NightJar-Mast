package dev.nightjar.mast.core.api.fakes.service

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.BaselineSnapshot
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.service.detection.BaselineKey
import dev.nightjar.mast.core.api.service.detection.BaselineQuery
import dev.nightjar.mast.core.api.service.detection.ContextService
import dev.nightjar.mast.core.api.service.detection.CorrelationRule
import dev.nightjar.mast.core.api.service.detection.FindingSink
import dev.nightjar.mast.core.api.service.detection.GateFunctions
import dev.nightjar.mast.core.api.service.detection.IncidentCandidate
import dev.nightjar.mast.core.api.service.detection.IncidentFeed
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Gate results that the test sets. A gate without a set result has not fired, with the explanation
 * key `gate_<id>`. [evaluate] never throws and never blocks.
 */
public class FakeGateFunctions : GateFunctions {
    private val results = java.util.concurrent.ConcurrentHashMap<GateId, GateResult>()

    /** Sets the result of [gate]. */
    public fun set(result: GateResult) {
        results[result.id] = result
    }

    /** Removes every set result. */
    public fun clear() {
        results.clear()
    }

    override fun evaluate(gate: GateId, atElapsedNs: Long): GateResult =
        results[gate] ?: GateResult(gate, fired = false, explanationKey = "gate_${gate.id}", evidence = emptyMap())
}

/**
 * An in-memory [ContextService]. Each SIM slot has its own context flow, null ("unknown") until the
 * test sets it, and its own [FakeGateFunctions]. The device slot is a programming error.
 */
public class FakeContextService : ContextService {
    private val contexts = java.util.concurrent.ConcurrentHashMap<SimSlot, MutableStateFlow<SimContext?>>()
    private val gateFunctions = java.util.concurrent.ConcurrentHashMap<SimSlot, FakeGateFunctions>()

    /** Sets the context of [sim]. Null means "unknown". */
    public fun setContext(sim: SimSlot, context: SimContext?) {
        flowOf(sim).value = context
    }

    override fun context(sim: SimSlot): StateFlow<SimContext?> = flowOf(sim).asStateFlow()

    override fun gates(sim: SimSlot): FakeGateFunctions {
        require(!sim.isDevice) { "A context belongs to a SIM slot, not the device" }
        return gateFunctions.getOrPut(sim) { FakeGateFunctions() }
    }

    private fun flowOf(sim: SimSlot): MutableStateFlow<SimContext?> {
        require(!sim.isDevice) { "A context belongs to a SIM slot, not the device" }
        return contexts.getOrPut(sim) { MutableStateFlow(null) }
    }
}

/**
 * An in-memory [BaselineQuery]. A SIM counts as learning until the test calls [setLearning] with
 * false for it, so an unknown SIM is learning, as the contract says.
 */
public class FakeBaselineQuery : BaselineQuery {
    private val snapshots = java.util.concurrent.ConcurrentHashMap<BaselineKey, BaselineSnapshot>()
    private val ready: MutableSet<SimSlot> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Stores [snapshot] under its key. */
    public fun put(snapshot: BaselineSnapshot) {
        snapshots[BaselineKey.of(snapshot)] = snapshot
    }

    /** Sets whether the baselines of [sim] still learn. */
    public fun setLearning(sim: SimSlot, learning: Boolean) {
        if (learning) ready.remove(sim) else ready.add(sim)
    }

    override fun snapshot(key: BaselineKey): BaselineSnapshot? = snapshots[key]

    override fun learning(sim: SimSlot): Boolean = sim !in ready
}

/**
 * A [FindingSink] with a bounded queue. [submit] suspends while the queue holds [capacity] findings
 * and returns when every finding is queued. [drain] takes the queued findings, as the correlator
 * does. [received] lists every finding ever queued (the newest [MAX_RECEIVED]).
 */
public class FakeFindingSink(public val capacity: Int = DEFAULT_CAPACITY) : FindingSink {
    init {
        require(capacity >= 1) { "The capacity must be 1 or more: $capacity" }
    }

    private val lock = Any()
    private val queue = MutableStateFlow<List<Finding>>(emptyList())
    private val all = ArrayList<Finding>()

    /** Every finding ever queued, oldest first. */
    public val received: List<Finding>
        get() = synchronized(lock) { all.toList() }

    /** The findings that wait in the queue now. */
    public val queued: List<Finding>
        get() = queue.value

    override suspend fun submit(findings: List<Finding>) {
        for (finding in findings) {
            while (true) {
                queue.first { it.size < capacity }
                val added = synchronized(lock) {
                    if (queue.value.size >= capacity) {
                        false
                    } else {
                        queue.value = queue.value + finding
                        all.add(finding)
                        while (all.size > MAX_RECEIVED) all.removeAt(0)
                        true
                    }
                }
                if (added) break
            }
        }
    }

    /** Takes and returns every queued finding. */
    public fun drain(): List<Finding> = synchronized(lock) {
        val taken = queue.value
        queue.value = emptyList()
        taken
    }

    public companion object {
        /** The default queue size. */
        public const val DEFAULT_CAPACITY: Int = 256

        /** The most findings that [received] keeps. */
        public const val MAX_RECEIVED: Int = 10_000
    }
}

/**
 * An in-memory [IncidentFeed].
 *
 * - [ready] is false until [markReady]. While it is false, [worstOpen24h] is null.
 * - [upsert] stores an incident and emits one [IncidentUpdate]: OPENED for a new incident, CLOSED
 *   when an open incident closes, else UPDATED with the previous verdict. The emit suspends while a
 *   collector is [CHANGE_BUFFER] updates behind, so a slow collector misses no change.
 * - [open] lists the open incidents, newest start first.
 * - [worstOpen24h] is the strongest verdict of the open incidents whose last activity is in the
 *   24 hours before [clock]; call [refresh] after moving the clock.
 */
public class FakeIncidentFeed(private val clock: Clock = FakeClock()) : IncidentFeed {
    private val lock = Any()
    private val incidents = LinkedHashMap<IncidentId, Incident>()
    private val readyFlow = MutableStateFlow(false)
    private val openFlow = MutableStateFlow<List<Incident>>(emptyList())
    private val worstFlow = MutableStateFlow<Verdict?>(null)
    private val changeFlow = MutableSharedFlow<IncidentUpdate>(extraBufferCapacity = CHANGE_BUFFER)

    override val ready: StateFlow<Boolean> = readyFlow.asStateFlow()
    override val open: StateFlow<List<Incident>> = openFlow.asStateFlow()
    override val worstOpen24h: StateFlow<Verdict?> = worstFlow.asStateFlow()

    override fun changes(): Flow<IncidentUpdate> = changeFlow.asSharedFlow()

    /** Ends the loading state. */
    public fun markReady() {
        synchronized(lock) {
            readyFlow.value = true
            publishLocked()
        }
    }

    /** Stores [incident] and emits its change. */
    public suspend fun upsert(incident: Incident) {
        val update = synchronized(lock) {
            val previous = incidents[incident.id]
            incidents[incident.id] = incident
            publishLocked()
            when {
                previous == null -> IncidentUpdate(incident, IncidentChange.OPENED)
                previous.open && !incident.open -> IncidentUpdate(incident, IncidentChange.CLOSED, previous.verdict)
                else -> IncidentUpdate(incident, IncidentChange.UPDATED, previous.verdict)
            }
        }
        changeFlow.emit(update)
    }

    /** Computes [open] and [worstOpen24h] again, for example after the clock moved. */
    public fun refresh() {
        synchronized(lock) { publishLocked() }
    }

    private fun publishLocked() {
        val openNow = incidents.values.filter { it.open }.sortedWith(
            compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value },
        )
        openFlow.value = openNow
        val since = clock.wallMs().let { if (it < Long.MIN_VALUE + DAY_MS) Long.MIN_VALUE else it - DAY_MS }
        worstFlow.value = if (!readyFlow.value) {
            null
        } else {
            openNow.filter { it.endEpochMs >= since }.maxByOrNull { it.verdict.code }?.verdict
        }
    }

    public companion object {
        /** How many updates a collector may fall behind before [upsert] waits. */
        public const val CHANGE_BUFFER: Int = 256

        private const val DAY_MS = 24L * 60 * 60 * 1_000
    }
}

/**
 * A [CorrelationRule] that answers from a function, for tests of the code that runs rules. A
 * function that throws gives null, as the contract says a rule never throws.
 */
public class FakeCorrelationRule(
    override val id: String = "fake_rule",
    private val answer: (IncidentCandidate, List<Finding>) -> Verdict? = { _, _ -> null },
) : CorrelationRule {
    init {
        require(id.isNotBlank()) { "A rule needs an ID" }
    }

    override fun match(candidate: IncidentCandidate, evidence: List<Finding>): Verdict? = try {
        answer(candidate, evidence)
    } catch (e: RuntimeException) {
        null
    }
}
