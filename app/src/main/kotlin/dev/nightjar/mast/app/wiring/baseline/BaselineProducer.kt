package dev.nightjar.mast.app.wiring.baseline

import dev.nightjar.mast.baseline.stats.BaselineMetric
import dev.nightjar.mast.baseline.stats.MetricId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.detection.analyzers.common.ModemSubsystems
import dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.ImsiExposureRatioAnalyzer
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import java.util.Optional
import dev.nightjar.mast.baseline.stats.BaselineKey as StatsKey

/** Where the producer puts its samples and incident notes: the baseline store. */
interface BaselineSink {
    /** Adds [amount] events of a count metric at [atMs]. */
    fun addCount(key: StatsKey, atMs: Long, amount: Long)

    /** Adds [successes] out of [trials] of a ratio metric at [atMs]. */
    fun addTrials(key: StatsKey, atMs: Long, successes: Long, trials: Long)

    /** Adds observed time from [fromMs] to [toMs] of a count metric. */
    fun addExposure(key: StatsKey, fromMs: Long, toMs: Long)

    /** Notes that the incident [id] is open on the SIM [iccidHash]. */
    fun incidentOpened(iccidHash: String, id: IncidentId)

    /** Notes that the incident [id] on the SIM [iccidHash] closed with [verdict]. */
    fun incidentClosed(iccidHash: String, id: IncidentId, verdict: Verdict?)

    /**
     * Notes that every incident that is open now was announced. A held sample that waits for an
     * incident that was saved before the restart and that is not open now is discarded.
     */
    fun incidentsReconciled()
}

/**
 * Turns bus events into baseline samples, for the metrics of the baselines config file.
 *
 * Keys: the ICCID hash of the SIM in the event slot now and the network that serves it (the same
 * network the analyzers query with). An event whose SIM or network is not known gives no sample.
 *
 * Metrics:
 * - `rejects_per_hour:cause_<n>`: network rejects, one baseline for each reject cause value. The
 *   config names the qualifier a cause class but defines no classes, so each cause is its own class.
 * - `identity_exposure_per_connection`: one trial for each radio connection setup, a success when
 *   an identity request for a permanent identity, or a reject that forces one, comes during that
 *   connection. A connection ends at the next setup or after [CONNECTION_MAX_MS].
 * - `crashes_per_week`: modem crashes (the modem subsystem of the device profile goes to crashed),
 *   one for each SIM that is present.
 * - `log_packets_per_idle_minute` is not fed: no event tells how long the radio was idle, so the
 *   observed time of that metric is not known.
 *
 * Observed time (count metrics): [tick] adds the time since the last tick for each present SIM. The
 * ticks come from bus events and app events, not from a timer, so a quiet hour still counts as
 * observed. Time while the phone sleeps counts: monitoring runs on, and the modem state of the
 * sleep is read at wake. A process that did not run has no last tick, so a time when the app did
 * not run is never observed. The time is kept back for [GAP_GRACE_MS] and a monitoring gap that
 * overlaps it is cut out, so an hour with no data is not learned as a quiet hour.
 *
 * Incidents: the SIMs of an open incident hold their samples; the store folds them in only when the
 * incident closes as Info. The ICCID hashes are kept from the open, so a SIM change does not move
 * the close to another SIM.
 *
 * Only events with medium or high confidence count. This class is safe to call from many threads.
 *
 * @param sink The baseline store.
 * @param hashOf The ICCID hash of the SIM in a slot now, or null when not known.
 * @param servingPlmn The network that serves a slot at an elapsed time, or null when not known.
 * @param modemSubsystems The modem subsystem names of the device profile.
 * @param slots The SIM slots that [tick] looks at.
 */
class BaselineProducer(
    private val sink: BaselineSink,
    private val hashOf: (SimSlot) -> String?,
    private val servingPlmn: (SimSlot, Long) -> Plmn?,
    private val modemSubsystems: Optional<ModemSubsystems>,
    private val slots: List<SimSlot> = DEFAULT_SLOTS,
) {
    /** The key parts of one SIM on one network. */
    private data class Base(val hash: String, val plmn: Plmn)

    private class Connection(val base: Base, val atMs: Long, var exposed: Boolean)

    private class Observed(val base: Base, var fromMs: Long, var toMs: Long)

    private class SlotState {
        var lastTick: Pair<Base, Long>? = null
        var connection: Connection? = null
        var lastBaseNote: String? = null
        val observed = ArrayDeque<Observed>()
    }

    private val lock = Any()
    private val states = HashMap<Int, SlotState>()
    private val gaps = ArrayDeque<LongRange>()
    private val causes = LinkedHashMap<Base, LinkedHashSet<String>>()
    private val incidentSims = LinkedHashMap<Long, Set<String>>()
    private var dropped = 0L

    /** Samples that were not made because a value was missing or a bound was full. */
    val droppedSamples: Long get() = synchronized(lock) { dropped }

    /** Reads one bus event. */
    fun onEvent(event: NormalizedEvent): Unit = synchronized(lock) {
        val wall = event.ts_wall_ms
        if (wall <= 0L) {
            dropped++
            return
        }
        event.monitoring_gap?.let { gap ->
            val from = wall - (event.ts_elapsed_ns - gap.start_elapsed_ns) / NS_PER_MS
            val to = wall - (event.ts_elapsed_ns - gap.end_elapsed_ns) / NS_PER_MS
            if (to > from) {
                gaps.addLast(from until to)
                while (gaps.size > MAX_GAPS) gaps.removeFirst()
            }
            return
        }
        val sure = event.confidence == Confidence.CONFIDENCE_MEDIUM || event.confidence == Confidence.CONFIDENCE_HIGH
        if (!sure) return
        event.modem_crash?.let { crash ->
            onCrash(crash, event, wall)
            return
        }
        if (event.sim < 0) return
        val slot = SimSlot(event.sim)
        val base = baseOf(slot, event.ts_elapsed_ns)
        val reject = event.reject_received
        val identity = event.identity_requested
        val rrc = event.rrc_event_observed
        if (reject == null && identity == null && rrc == null) return
        if (base == null) {
            dropped++
            return
        }
        val state = states.getOrPut(slot.index) { SlotState() }
        if (reject != null) {
            onReject(reject, base, state, wall)
        }
        if (identity != null && identity.identity_type in ImsiExposureRatioAnalyzer.EXPOSED_IDENTITIES) {
            state.connection?.takeIf { it.base == base }?.exposed = true
        }
        if (rrc != null && rrc.kind == RrcEventObserved.Kind.KIND_CONNECTION_SETUP) {
            closeConnection(state)
            state.connection = Connection(base, wall, exposed = false)
        }
    }

    /**
     * Adds the observed time since the last tick for each present SIM, writes the observed time
     * that is older than [GAP_GRACE_MS] without the monitoring gaps, and ends old connections.
     *
     * @param nowMs the wall clock now.
     * @param nowElapsedNs the boot clock now, in nanoseconds.
     */
    fun tick(nowMs: Long, nowElapsedNs: Long): Unit = synchronized(lock) {
        for (slot in slots) {
            val state = states.getOrPut(slot.index) { SlotState() }
            val base = baseOf(slot, nowElapsedNs)
            val note = when {
                base != null -> "known"
                hashOf(slot) == null -> "SIM unknown"
                else -> "serving network unknown"
            }
            if (note != state.lastBaseNote) {
                state.lastBaseNote = note
                NjLog.i(TAG, "Observed time of SIM ${slot.index + 1}: $note")
            }
            val last = state.lastTick
            if (base != null && last != null && last.first == base) {
                val step = nowMs - last.second
                if (step >= 1L) observe(state, base, last.second, nowMs)
            }
            state.lastTick = base?.let { it to nowMs }
            state.connection?.let { if (nowMs - it.atMs >= CONNECTION_MAX_MS) closeConnection(state) }
            commit(state, nowMs - GAP_GRACE_MS)
        }
        val oldest = nowMs - MAX_GAP_AGE_MS
        while (gaps.isNotEmpty() && gaps.first().last < oldest) gaps.removeFirst()
    }

    /** Notes an incident change: its SIMs hold samples while it is open. */
    fun onIncident(update: IncidentUpdate): Unit = synchronized(lock) {
        val incident = update.incident
        val id = incident.id
        when {
            update.change == IncidentChange.CLOSED || !incident.open -> {
                val hashes = incidentSims.remove(id.value) ?: hashesOf(incident)
                for (hash in hashes) sink.incidentClosed(hash, id, incident.verdict)
            }
            else -> opened(incident)
        }
    }

    /**
     * Notes the incidents that are open now, for example the stored ones at app start. The list is
     * complete, so the sink then drops the saved held samples of an incident that is no longer open
     * (it closed while the app did not run).
     */
    fun onOpenIncidents(open: List<Incident>): Unit = synchronized(lock) {
        open.filter { it.open }.forEach { opened(it) }
        sink.incidentsReconciled()
    }

    private fun opened(incident: Incident) {
        val known = incidentSims[incident.id.value].orEmpty()
        val hashes = known + hashesOf(incident)
        if (hashes.isEmpty()) return
        incidentSims[incident.id.value] = hashes
        while (incidentSims.size > MAX_INCIDENTS) incidentSims.remove(incidentSims.keys.first())
        for (hash in hashes - known) sink.incidentOpened(hash, incident.id)
    }

    private fun hashesOf(incident: Incident): Set<String> = incident.sims.mapNotNull(hashOf).toSet()

    private fun onCrash(crash: ModemCrash, event: NormalizedEvent, wall: Long) {
        if (crash.to_state != ModemCrash.ModemState.MODEM_STATE_CRASHED) return
        if (!ModemSubsystems.matches(modemSubsystems, crash.subsystem)) return
        for (slot in slots) {
            val base = baseOf(slot, event.ts_elapsed_ns) ?: continue
            sink.addCount(key(base, BaselineMetric.CRASHES_PER_WEEK), wall, 1L)
        }
    }

    private fun onReject(reject: RejectReceived, base: Base, state: SlotState, wall: Long) {
        val detachNoReattach = reject.procedure == RejectReceived.Procedure.PROCEDURE_DETACH_NW &&
            reject.reattach_required == false
        val forcing = reject.cause.toInt() in ImsiExposureRatioAnalyzer.FORCING_CAUSES || detachNoReattach
        if (forcing) state.connection?.takeIf { it.base == base }?.exposed = true
        if (reject.cause <= 0) return
        val qualifier = "$CAUSE_PREFIX${reject.cause}"
        val seen = causes.getOrPut(base) { LinkedHashSet() }
        if (qualifier !in seen && seen.size >= MAX_CAUSES) {
            dropped++
            return
        }
        seen += qualifier
        while (causes.size > MAX_BASES) causes.remove(causes.keys.first())
        sink.addCount(key(base, BaselineMetric.REJECTS_PER_HOUR, qualifier), wall, 1L)
    }

    private fun closeConnection(state: SlotState) {
        val connection = state.connection ?: return
        state.connection = null
        val exposed = if (connection.exposed) 1L else 0L
        val key = key(connection.base, BaselineMetric.IDENTITY_EXPOSURE_PER_CONNECTION)
        sink.addTrials(key, connection.atMs, exposed, 1L)
    }

    private fun observe(state: SlotState, base: Base, fromMs: Long, toMs: Long) {
        val tail = state.observed.lastOrNull()
        if (tail != null && tail.base == base && tail.toMs == fromMs) {
            tail.toMs = toMs
        } else {
            state.observed.addLast(Observed(base, fromMs, toMs))
            while (state.observed.size > MAX_OBSERVED) {
                state.observed.removeFirst()
                dropped++
            }
        }
    }

    /** Writes the observed time up to [untilMs], with every monitoring gap cut out. */
    private fun commit(state: SlotState, untilMs: Long) {
        while (true) {
            val head = state.observed.firstOrNull() ?: return
            if (head.fromMs >= untilMs) return
            val end = minOf(head.toMs, untilMs)
            for (piece in withoutGaps(head.fromMs, end)) {
                for (key in countKeys(head.base)) sink.addExposure(key, piece.first, piece.last + 1)
            }
            if (end >= head.toMs) {
                state.observed.removeFirst()
            } else {
                // The rest waits for the next tick: never write the same time twice.
                head.fromMs = end
                return
            }
        }
    }

    private fun withoutGaps(fromMs: Long, toMs: Long): List<LongRange> {
        if (toMs <= fromMs) return emptyList()
        var pieces = listOf(fromMs until toMs)
        for (gap in gaps) {
            pieces = pieces.flatMap { piece ->
                if (gap.last < piece.first || gap.first > piece.last) {
                    listOf(piece)
                } else {
                    listOfNotNull(
                        (piece.first until gap.first).takeIf { !it.isEmpty() },
                        (gap.last + 1..piece.last).takeIf { !it.isEmpty() },
                    )
                }
            }
        }
        return pieces
    }

    private fun countKeys(base: Base): List<StatsKey> {
        val keys = mutableListOf(
            key(base, BaselineMetric.CRASHES_PER_WEEK),
        )
        causes[base]?.forEach { keys += key(base, BaselineMetric.REJECTS_PER_HOUR, it) }
        return keys
    }

    private fun baseOf(slot: SimSlot, elapsedNs: Long): Base? {
        val hash = hashOf(slot) ?: return null
        val plmn = servingPlmn(slot, elapsedNs) ?: return null
        return Base(hash, plmn)
    }

    private fun key(base: Base, metric: BaselineMetric, qualifier: String? = null): StatsKey =
        StatsKey(base.hash, base.plmn, MetricId(metric, qualifier))

    companion object {
        private const val TAG = "NightJarBaseline"

        /** The slots of a dual-SIM phone. */
        val DEFAULT_SLOTS: List<SimSlot> = listOf(SimSlot(0), SimSlot(1))

        /** A connection with no next setup ends after this long. */
        const val CONNECTION_MAX_MS: Long = 3_600_000L

        /** Observed time waits this long for a late monitoring gap before it is written. */
        const val GAP_GRACE_MS: Long = 15 * 60_000L

        /** The reject cause qualifier prefix, for example `cause_15`. */
        const val CAUSE_PREFIX: String = "cause_"

        /** The most reject cause baselines for one SIM and network. */
        const val MAX_CAUSES: Int = 32

        private const val NS_PER_MS = 1_000_000L
        private const val MAX_GAPS = 64
        private const val MAX_GAP_AGE_MS = 2 * GAP_GRACE_MS
        private const val MAX_BASES = 16
        private const val MAX_INCIDENTS = 256
        private const val MAX_OBSERVED = 256
    }
}
