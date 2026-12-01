package dev.nightjar.mast.detection.health.registry

import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import nightjar.contract.v1.NormalizedEvent

/**
 * The health registry of the app.
 *
 * - [report] keeps the newest report of each component: a later call replaces the earlier one.
 *   Invalid component IDs, and new components beyond [HealthRegistry.MAX_COMPONENTS], are ignored
 *   and counted in [droppedReports].
 * - A component that is expected ([expect]) but has not reported shows in [statuses] as
 *   [SourceState.UNKNOWN], never as live.
 * - [blindSpots] lists, oldest first:
 *   - each capability that does not work or is not confirmed (unavailable, needs an install or a
 *     permission, unverified), with the reason of the capability registry;
 *   - one blind spot for all capabilities until the first capability state arrives;
 *   - each component whose state is not live, the unknown ones too.
 *   A blind spot keeps its start time while it stays.
 * - [start] feeds the capability states and the pipeline-health events of the bus (the analyzer
 *   health events among them) into the registry.
 *
 * Every method is thread-safe.
 *
 * @param wallMs the wall clock, in milliseconds since the epoch.
 */
class PipelineHealthRegistry(private val wallMs: () -> Long) : HealthRegistry {

    private val lock = Any()
    private val statusFlow = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
    private val blindFlow = MutableStateFlow<List<BlindSpot>>(emptyList())

    // Guarded by lock.
    private val reported = LinkedHashMap<String, PipelineHealth>()
    private val expected = LinkedHashSet<String>()
    private var capabilities: Map<CapabilityId, Availability>? = null
    private val since = HashMap<String, Long>()
    private var dropped = 0L

    init {
        synchronized(lock) { publishLocked() }
    }

    override val statuses: StateFlow<Map<String, PipelineHealth>> = statusFlow.asStateFlow()

    override val blindSpots: StateFlow<List<BlindSpot>> = blindFlow.asStateFlow()

    /** The number of ignored reports and events. */
    val droppedReports: Long
        get() = synchronized(lock) { dropped }

    override fun report(component: String, health: PipelineHealth) {
        synchronized(lock) {
            if (!validId(component) || (component !in reported && componentCountLocked() >= MAX_KEPT)) {
                dropped = saturatingInc(dropped)
                return
            }
            reported[component] = health
            publishLocked()
        }
    }

    /**
     * Declares that [component] should report. Until it does, it shows as unknown and adds a blind
     * spot. Returns false for an invalid ID or when the registry is full.
     */
    fun expect(component: String): Boolean = synchronized(lock) {
        if (!validId(component)) return false
        if (component in reported || component in expected) return true
        if (componentCountLocked() >= MAX_KEPT) return false
        expected += component
        publishLocked()
        true
    }

    /** Takes a new state of all capabilities. It replaces the earlier one. */
    fun updateCapabilities(availability: Map<CapabilityId, Availability>) {
        synchronized(lock) {
            capabilities = availability.toMap()
            publishLocked()
        }
    }

    /**
     * Records the pipeline-health body of [event]. Events without one are ignored. Returns true
     * when the event changed the registry input.
     */
    fun onEvent(event: NormalizedEvent): Boolean {
        val body = event.pipeline_health ?: return false
        val component = HealthEventMapping.componentKey(body, event.sim)
        if (component == null) {
            synchronized(lock) { dropped = saturatingInc(dropped) }
            return false
        }
        val before = droppedReports
        report(component, HealthEventMapping.toHealth(body, event.ts_wall_ms))
        return droppedReports == before
    }

    /**
     * Starts the feeds in [scope]: [capabilities] for the capability blind spots and [events] for
     * the pipeline-health events. A feed that fails stops; its last input stays.
     *
     * When the capability feed fails, the registry collects it again once at the next event of
     * [restartOn] (for example the app comes to the foreground), and again after each later failure
     * and event. No timer runs: without an event nothing tries again. Only an event that comes after a
     * try starts counts for the next try; an event that comes between a failure and the wait is kept.
     * When [restartOn] ends, the feed stays stopped after its next failure.
     */
    fun start(
        capabilities: Flow<Map<CapabilityId, Availability>>,
        events: Flow<NormalizedEvent>,
        scope: CoroutineScope,
        restartOn: Flow<Unit> = emptyFlow(),
    ): List<Job> = listOf(
        scope.launch { feedCapabilities(capabilities, restartOn) },
        scope.launch { guarded("health event") { events.collect { onEvent(it) } } },
    )

    private suspend fun feedCapabilities(
        capabilities: Flow<Map<CapabilityId, Availability>>,
        restartOn: Flow<Unit>,
    ): Unit = coroutineScope {
        // The events are kept (at most one) from the start, so an event that comes between a failure
        // and the wait is not lost. Events before a try are dropped: they cannot change its outcome.
        val events = Channel<Unit>(Channel.CONFLATED)
        val feeder = launch {
            try {
                restartOn.collect { events.trySend(Unit) }
            } finally {
                // An ended event flow: a waiting value is still received, then the wait sees the end.
                events.close()
            }
        }
        try {
            while (true) {
                drain(events)
                val failed = !guarded("capability") { capabilities.collect { updateCapabilities(it) } }
                // A feed that ended normally has nothing more to give.
                if (!failed) return@coroutineScope
                // Wait for the next event that can change the outcome. An ended event flow ends the feed.
                if (events.receiveCatching().isClosed) return@coroutineScope
            }
        } finally {
            feeder.cancel()
        }
    }

    /** Drops the events that are waiting in [events]. The channel is conflated, so it holds one at most. */
    private fun drain(events: ReceiveChannel<Unit>) {
        var more = events.tryReceive().isSuccess
        while (more) more = events.tryReceive().isSuccess
    }

    /** Runs [block]. Returns false when it failed; the failure is counted and logged once. */
    private suspend fun guarded(feed: String, block: suspend () -> Unit): Boolean {
        try {
            block()
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // The feed stopped. The registry keeps its last state, and later reports still count.
            synchronized(lock) { dropped = saturatingInc(dropped) }
            NjLog.w(LOG_TAG, "The $feed feed of the health registry stopped.", e)
            return false
        }
    }

    /** Called with [lock] held. */
    private fun componentCountLocked(): Int = (reported.keys + expected).size

    /** Called with [lock] held. Builds both flows from the inputs. */
    private fun publishLocked() {
        val now = wallMs().coerceAtLeast(0L)
        val shown = LinkedHashMap<String, PipelineHealth>()
        for (component in expected) {
            if (component !in reported) shown[component] = NO_REPORT
        }
        shown.putAll(reported)

        val current = LinkedHashMap<String, Pair<String, CapabilityId?>>()
        val known = capabilities
        if (known == null) {
            current[CAPABILITIES_COMPONENT] = REASON_CAPABILITIES_UNKNOWN to null
        } else {
            for ((id, availability) in known) {
                if (!isBlind(availability.status)) continue
                val reason = availability.reasonKey.ifBlank { REASON_CAPABILITY }
                current[CAPABILITY_PREFIX + id.value] = reason to id
            }
        }
        for ((component, health) in shown) {
            if (health.state == SourceState.LIVE) continue
            current[component] = (health.reasonKey ?: REASON_NOT_LIVE) to null
        }

        since.keys.retainAll(current.keys)
        val spots = current.map { (component, value) ->
            val start = since.getOrPut(component) { now }
            BlindSpot(component, value.first, value.second, start)
        }
        statusFlow.value = shown
        blindFlow.value = spots.sortedWith(compareBy<BlindSpot> { it.sinceMs }.thenBy { it.component })
    }

    /**
     * True when a capability makes a blind spot. A degraded capability is usable (a partial stream,
     * for example precise call state with only the phone permission): it makes no blind spot and so
     * never reads as a fault on a stock phone. The degraded claim itself stays, because it ranks the
     * providers of the capability registry (a full provider wins over a partial one).
     */
    private fun isBlind(status: AvailabilityStatus): Boolean = when (status) {
        AvailabilityStatus.AVAILABLE, AvailabilityStatus.DEGRADED -> false
        AvailabilityStatus.UNAVAILABLE,
        AvailabilityStatus.NEEDS_INSTALL,
        AvailabilityStatus.NEEDS_PERMISSION,
        AvailabilityStatus.UNVERIFIED,
        -> true
    }

    private fun validId(component: String): Boolean =
        component.isNotBlank() && component.length <= HealthRegistry.MAX_COMPONENT_ID

    private fun saturatingInc(value: Long): Long = if (value == Long.MAX_VALUE) value else value + 1

    companion object {
        /** The reason of an expected component that has not reported. */
        const val REASON_NO_REPORT: String = "health_no_report"

        /** The reason of a component that is not live and gave no reason. */
        const val REASON_NOT_LIVE: String = "health_not_live"

        /** The reason of a capability that does not work and gave no reason. */
        const val REASON_CAPABILITY: String = "health_capability_missing"

        /** The reason of the blind spot before the first capability state. */
        const val REASON_CAPABILITIES_UNKNOWN: String = "health_capabilities_unknown"

        /** The blind-spot component before the first capability state. */
        const val CAPABILITIES_COMPONENT: String = "capabilities"

        /** The prefix of a capability blind spot, followed by the capability ID. */
        const val CAPABILITY_PREFIX: String = "capability:"

        private const val MAX_KEPT: Int = HealthRegistry.MAX_COMPONENTS

        private const val LOG_TAG: String = "NightJarHealth"

        private val NO_REPORT = PipelineHealth(SourceState.UNKNOWN, reasonKey = REASON_NO_REPORT)
    }
}
