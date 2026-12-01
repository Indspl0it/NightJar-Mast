package dev.nightjar.mast.quality.perf

import android.os.SystemClock
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.core.api.model.detection.IncidentId
import javax.inject.Inject
import javax.inject.Singleton
import nightjar.contract.v1.NormalizedEvent

/**
 * One measured alert: the time from the bridge timestamp of the last triggering frame on the SIM to
 * the call of `Notifier.post`.
 *
 * @property sim the SIM slot of the alert.
 * @property latencyMs the latency, or null when no triggering frame was seen on that SIM before the
 *   post. Null is unknown, never fast.
 * @property postedElapsedMs when the post was called, in elapsed-realtime milliseconds.
 */
public data class AlertSample(val sim: Int, val latencyMs: Long?, val postedElapsedMs: Long)

/**
 * Debug builds only. Measures the alert latency of the performance test.
 *
 * - [onEvent] keeps, per SIM, the bridge timestamp (`ts_elapsed_ns`, the elapsed-realtime clock of
 *   the boot) of the last triggering event: an identity request or a redirect.
 * - [onPost] takes one sample when the notifier posts. A trigger that is older than the last post
 *   on that SIM still counts, because one sequence can give one post only.
 *
 * Bounded: it keeps at most [MAX_SAMPLES] samples and counts the samples that it dropped. It never
 * throws. It reads and writes nothing else.
 */
@Singleton
public class AlertLatencyProbe internal constructor(private val nowNs: () -> Long) {

    @Inject
    public constructor() : this(SystemClock::elapsedRealtimeNanos)

    private val lock = Any()
    private val lastTriggerNs = HashMap<Int, Long>()
    private val samples = ArrayDeque<AlertSample>()
    private var dropped = 0L

    /** Keeps the time of [event] when it is a triggering event with a valid time. */
    public fun onEvent(event: NormalizedEvent) {
        if (EventType.of(event) !in TRIGGERS) return
        val ts = event.ts_elapsed_ns
        if (ts <= 0L || event.sim < MIN_SIM) return
        synchronized(lock) {
            if (lastTriggerNs.size >= MAX_SIMS && event.sim !in lastTriggerNs) return
            val known = lastTriggerNs[event.sim]
            if (known == null || ts >= known) lastTriggerNs[event.sim] = ts
        }
    }

    /** Takes one sample for [alert], posted now. */
    public fun onPost(alert: AlertRequest) {
        val now = nowNs()
        val sim = alert.sim.index
        synchronized(lock) {
            val trigger = lastTriggerNs[sim]
            val latency = trigger?.let { (now - it).takeIf { d -> d >= 0L }?.div(NS_PER_MS) }
            if (samples.size >= MAX_SAMPLES) {
                samples.removeFirst()
                dropped += 1
            }
            samples.addLast(AlertSample(sim, latency, now / NS_PER_MS))
        }
    }

    /** The samples, oldest first, and the count of dropped samples. */
    public fun snapshot(): Pair<List<AlertSample>, Long> = synchronized(lock) { samples.toList() to dropped }

    /** Forgets every sample and every trigger time, for the start of a run. */
    public fun reset() {
        synchronized(lock) {
            samples.clear()
            lastTriggerNs.clear()
            dropped = 0L
        }
    }

    /** Feeds [onEvent] from [bus] until the caller is cancelled. */
    public suspend fun watch(bus: EventBus) {
        bus.events(FILTER).collect { onEvent(it) }
    }

    public companion object {
        /** The most samples that the probe keeps. */
        public const val MAX_SAMPLES: Int = 1_024

        private const val MAX_SIMS = 8
        private const val MIN_SIM = -1
        private const val NS_PER_MS = 1_000_000L
        private val TRIGGERS = setOf(EventType.IDENTITY_REQUESTED, EventType.REDIRECT_OBSERVED)
        private val FILTER = EventFilter(types = TRIGGERS)
    }
}

/**
 * Debug builds only. A notifier that gives each post to [probe] and then to [delegate]. A probe
 * failure never stops the post. The app binds it around its notifier in debug builds.
 */
public class ProbingNotifier(
    private val delegate: Notifier,
    private val probe: AlertLatencyProbe,
) : Notifier {
    override suspend fun post(alert: AlertRequest) {
        try {
            probe.onPost(alert)
        } catch (e: RuntimeException) {
            // The measurement must never change what the user sees.
        }
        delegate.post(alert)
    }

    override suspend fun resolve(incidentId: IncidentId) {
        delegate.resolve(incidentId)
    }

    override suspend fun cancel(incidentId: IncidentId) {
        delegate.cancel(incidentId)
    }
}
