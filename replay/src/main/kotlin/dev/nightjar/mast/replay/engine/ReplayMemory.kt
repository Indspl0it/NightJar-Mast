package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.correlation.notify.NotificationIntent
import dev.nightjar.mast.replay.pipeline.correlation.NotificationIntentPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.NormalizedEvent

// The in-memory parts of one replay. None of them reaches a live service: a replay keeps its
// incidents, health reports and notification intents to itself.

/**
 * The incident store of one replay. It holds at most [maxIncidents] incidents; a new incident
 * after that throws, which the correlator counts as a failed step.
 */
internal class ReplayIncidentStore(private val maxIncidents: Int = DEFAULT_MAX_INCIDENTS) : IncidentStore {
    private val lock = Any()
    private val incidents = LinkedHashMap<Long, Incident>()
    private val findings = HashMap<Long, LinkedHashSet<Finding>>()
    private var nextId = 1L
    private val openFlow = MutableStateFlow<List<Incident>>(emptyList())

    override suspend fun upsert(incident: Incident): IncidentId {
        val stored = synchronized(lock) {
            require(incident.id.value >= 0L) { "An incident ID cannot be negative: ${incident.id.value}" }
            val id = if (incident.id.value == 0L) {
                check(incidents.size < maxIncidents) { "The replay holds at most $maxIncidents incidents." }
                IncidentId(nextId++)
            } else {
                incident.id
            }
            if (id.value >= nextId) nextId = id.value + 1
            val copy = if (incident.id == id) incident else incident.copy(id = id)
            incidents[id.value] = copy
            id
        }
        publishOpen()
        return stored
    }

    override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
        synchronized(lock) {
            if (id.value !in incidents) return
            val set = this.findings.getOrPut(id.value) { LinkedHashSet() }
            for (finding in findings) {
                if (set.size >= MAX_FINDINGS_PER_INCIDENT) break
                set += finding
            }
        }
    }

    override suspend fun get(id: IncidentId): Incident? = synchronized(lock) { incidents[id.value] }

    override fun observeOpen(): Flow<List<Incident>> = openFlow.asStateFlow()

    override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> = synchronized(lock) {
        incidents.values
            .filter { it.startEpochMs in fromMs..toMs }
            .sortedWith(compareByDescending<Incident> { it.startEpochMs }.thenByDescending { it.id.value })
            .take(limit.coerceAtLeast(0))
    }

    override suspend fun markReviewed(id: IncidentId) {
        synchronized(lock) { incidents[id.value]?.let { incidents[id.value] = it.copy(reviewed = true) } }
    }

    override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) {
        synchronized(lock) { incidents[id.value]?.let { incidents[id.value] = it.copy(userVerdict = verdict) } }
    }

    /** Every incident, by start time, then ID. */
    fun all(): List<Incident> = synchronized(lock) {
        incidents.values.sortedWith(compareBy<Incident> { it.startNs }.thenBy { it.id.value })
    }

    private fun publishOpen() {
        openFlow.value = synchronized(lock) { incidents.values.filter { it.open } }
    }

    companion object {
        const val DEFAULT_MAX_INCIDENTS: Int = 100_000
        private const val MAX_FINDINGS_PER_INCIDENT = 10_000
    }
}

/** The health registry of one replay: it counts the failed correlator steps and shows nothing. */
internal class ReplayHealth : HealthRegistry {
    private val state = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
    private val spots = MutableStateFlow<List<BlindSpot>>(emptyList())

    /** The reports with a degraded or off state, by reason. */
    val problems: MutableMap<String, Long> = LinkedHashMap()

    override fun report(component: String, health: PipelineHealth) {
        synchronized(problems) {
            if (health.state != SourceState.LIVE) {
                val key = health.reasonKey ?: health.state.name.lowercase()
                problems[key] = (problems[key] ?: 0L) + 1L
            }
        }
        state.value = state.value + (component to health)
    }

    override val statuses: StateFlow<Map<String, PipelineHealth>> = state.asStateFlow()

    override val blindSpots: StateFlow<List<BlindSpot>> = spots.asStateFlow()
}

/**
 * The call context of one replay. A recording keeps the call-state events of the phone
 * (CallStateChanged), so this context follows them as the app's call context does, and the lanes
 * drop the findings of a rule that is quiet during a call or an emergency call at the same moments
 * as the phone did.
 *
 * - A call is open from its first known state until it disconnects. The call hash links the events
 *   of one call; a call without a hash counts as one call with an empty key.
 * - Once a call of an episode is marked as an emergency call, the episode stays one until the last
 *   call ends, so a later event without the mark cannot make the call look normal in the middle.
 * - [initial] is the state before the first call-state event, for a recording that started during
 *   a call. It holds until the first call episode of the recording ends.
 * - At most [MAX_OPEN_CALLS] calls stay open; the oldest goes first, so a recording with lost
 *   hang-up events cannot grow the set without bound.
 */
internal class ReplayCallContext(initial: CallActivity) : CallContext {
    private val mutableState = MutableStateFlow(initial)
    private val mutableEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val open = LinkedHashSet<String>()
    private var base = initial
    private var emergencyEpisode = false

    override val state: StateFlow<CallActivity> = mutableState.asStateFlow()

    override val ended: SharedFlow<Unit> = mutableEnded.asSharedFlow()

    /** Follows the call state of [event]. An event without a call state changes nothing. */
    fun observe(event: NormalizedEvent) {
        val call = event.call_state_changed ?: return
        val key = call.call_hash?.value_?.hex().orEmpty()
        when (call.state) {
            CallStateChanged.State.STATE_UNSPECIFIED -> return
            CallStateChanged.State.STATE_DISCONNECTED -> {
                val wasInCall = mutableState.value != CallActivity.IDLE
                open.remove(key)
                if (open.isEmpty()) {
                    emergencyEpisode = false
                    // The call that the recording started in has ended too.
                    base = CallActivity.IDLE
                }
                mutableState.value = activity()
                if (wasInCall && mutableState.value == CallActivity.IDLE) mutableEnded.tryEmit(Unit)
            }
            CallStateChanged.State.STATE_DIALING,
            CallStateChanged.State.STATE_INCOMING,
            CallStateChanged.State.STATE_ALERTING,
            CallStateChanged.State.STATE_ACTIVE,
            CallStateChanged.State.STATE_HOLDING,
            -> {
                open.remove(key)
                open.add(key)
                while (open.size > MAX_OPEN_CALLS) open.remove(open.first())
                emergencyEpisode = emergencyEpisode || call.emergency
                mutableState.value = activity()
            }
        }
    }

    private fun activity(): CallActivity = when {
        base == CallActivity.EMERGENCY_CALL || (emergencyEpisode && open.isNotEmpty()) -> CallActivity.EMERGENCY_CALL
        base == CallActivity.CALL || open.isNotEmpty() -> CallActivity.CALL
        else -> CallActivity.IDLE
    }

    private companion object {
        const val MAX_OPEN_CALLS = 16
    }
}

/** Keeps the notification intents of one replay, at most [max]. It never delivers one. */
internal class ReplayIntents(private val max: Int) : NotificationIntentPort {
    private val kept = ArrayList<NotificationIntent>()

    /** The intents after [max]. */
    var dropped: Long = 0L
        private set

    override suspend fun deliver(intent: NotificationIntent) {
        synchronized(kept) {
            if (kept.size < max) kept += intent else dropped++
        }
    }

    fun all(): List<NotificationIntent> = synchronized(kept) { kept.toList() }
}
