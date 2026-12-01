package dev.nightjar.mast.app.wiring.recorder2

import dev.nightjar.mast.app.wiring.contextbus.AnalyzerEventBus
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.context.twog.TwoGPresenceLearner
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.store.IncidentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import nightjar.contract.v1.NormalizedEvent
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Feeds the 2G presence learner.
 *
 * - Events: every event after the context stage (the analyzer view of the bus), in bus order. The
 *   context records applied the event before it reaches this view, as the learner needs.
 * - Incidents: the incident change stream when this build has one. Otherwise the changes made from
 *   the open incident list of the incident store (see [OpenIncidentUpdates]). With neither, the
 *   learner gets no incidents, and only events.
 * - One event or incident that makes the learner throw is counted in [eventFailures] or
 *   [incidentFailures], and the next one goes on.
 * - A source flow that fails or ends is collected again at the next [resume] event. The bus and
 *   the streams do not replay, so changes in that time are not seen.
 * - The learner and the sources are looked up in [start]'s jobs, not on the calling thread.
 */
@Singleton
class TwoGPresenceFeed internal constructor(
    private val onEvent: suspend (NormalizedEvent) -> Unit,
    private val onIncident: suspend (IncidentUpdate) -> Unit,
    private val events: () -> Flow<NormalizedEvent>,
    private val incidents: () -> Flow<IncidentUpdate>?,
    private val resume: ResumeSignal,
) {
    @Inject
    constructor(
        learner: Provider<TwoGPresenceLearner>,
        @AnalyzerEventBus bus: Provider<EventBus>,
        stream: Optional<Provider<IncidentStream>>,
        store: Optional<Provider<IncidentStore>>,
        resume: ResumeSignal,
    ) : this(
        // The learner is a singleton: only the first get builds it.
        onEvent = { event -> learner.get().onEvent(event) },
        onIncident = { update -> learner.get().onIncident(update) },
        events = { bus.get().events(EventFilter.ALL) },
        incidents = { incidentSource(stream.orElse(null), store.orElse(null)) },
        resume = resume,
    )

    private val started = AtomicBoolean(false)
    private val eventFailureCount = AtomicLong(0L)
    private val incidentFailureCount = AtomicLong(0L)
    private val sourceFailureCount = AtomicLong(0L)

    /** Events that made the learner throw. */
    val eventFailures: Long get() = eventFailureCount.get()

    /** Incident changes that made the learner throw. */
    val incidentFailures: Long get() = incidentFailureCount.get()

    /** How often a source flow failed or ended and was collected again. */
    val sourceFailures: Long get() = sourceFailureCount.get()

    /** Starts the feed in [scope]. Returns false when it was already started. */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            follow(events) { event ->
                try {
                    onEvent(event)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    eventFailureCount.incrementAndGet()
                }
            }
        }
        scope.launch {
            val source = incidents() ?: return@launch
            follow({ source }) { update ->
                try {
                    onIncident(update)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    incidentFailureCount.incrementAndGet()
                }
            }
        }
        return true
    }

    private suspend fun <T> follow(source: () -> Flow<T>, handle: suspend (T) -> Unit) {
        resume.runOnEachEvent(onFailure = { sourceFailureCount.incrementAndGet() }) {
            source().collect { handle(it) }
            // The flow ended without an error: counted like a failure, then it waits for an event.
            sourceFailureCount.incrementAndGet()
        }
    }

    internal companion object {
        /** The incident change stream, else the changes of the store's open list, else null. */
        fun incidentSource(stream: Provider<IncidentStream>?, store: Provider<IncidentStore>?): Flow<IncidentUpdate>? =
            when {
                stream != null -> stream.get().updates()
                store != null -> OpenIncidentUpdates.from(store.get().observeOpen())
                else -> null
            }
    }
}
