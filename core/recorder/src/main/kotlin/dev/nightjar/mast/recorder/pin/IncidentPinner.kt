package dev.nightjar.mast.recorder.pin

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Optional
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The store port of the pin manager. The app joins it to the pin repository of the store, so
 * that retention keeps what is pinned.
 */
interface IncidentPinStore {
    /**
     * Pins the time window [fromMs] to [toMs] (wall clock, both included) to [incidentId] for all
     * SIMs. Pinning the same window again returns the pin that exists. Returns the pin id.
     */
    suspend fun pinWindow(incidentId: Long, fromMs: Long, toMs: Long): Long

    /** Pins the events with the bus sequence numbers [eventSeqs] to [incidentId]. */
    suspend fun pinEvidence(incidentId: Long, eventSeqs: Collection<Long>)

    /** Removes the pin [pinId]. Returns false when it does not exist (any more). */
    suspend fun unpin(pinId: Long): Boolean
}

/**
 * Keeps the recorded data around each incident.
 *
 * - An incident of verdict "suspicious" or higher gets a window pin from 10 minutes before its
 *   first activity to 10 minutes after its last activity. Each update moves the window end
 *   forward (and the start back, when the first activity moves back): the pin for the new window
 *   is written first, then the old pin is removed, so no moment is left without a pin. The window
 *   never shrinks while the manager follows the incident.
 * - Every incident, an "info" one too, gets its evidence events pinned. An "info" incident gets no
 *   window. An incident that rises from "info" gets its window at that update.
 * - An incident that is no longer open keeps its pins; the manager stops following it. Deleting
 *   an incident deletes its pins in the store (cascade); [onIncidentDeleted] also removes the
 *   window pin that the manager knows.
 * - The serving-cell sampler reads the open incidents itself and samples at 1 Hz while one of
 *   "suspicious" or higher is open, so the pin manager sends it no signal.
 *
 * A failed store call is counted in [failures] and tried again at the next change of the open
 * incidents. The manager follows at most [MAX_TRACKED] incidents and [MAX_EVIDENCE] evidence events
 * per incident; beyond that it still pins, but may pin a window or an event twice.
 */
@Singleton
class IncidentPinner(
    private val incidents: IncidentStore,
    private val store: IncidentPinStore?,
) : RecorderComponent {

    @Inject
    constructor(incidents: IncidentStore, store: Optional<IncidentPinStore>) : this(incidents, store.orElse(null))

    override val name: String = "incident_pinner"

    private class Tracked(var pinId: Long?, var fromMs: Long, var toMs: Long, val evidence: LinkedHashSet<Long>)

    private val lock = Mutex()
    private val tracked = LinkedHashMap<Long, Tracked>()
    private val failed = AtomicLong(0L)

    /** How many store calls failed. */
    val failures: Long get() = failed.get()

    override suspend fun run() {
        // Without a store port there is nothing to pin into; the component is done.
        if (store == null) return
        incidents.observeOpen().collect { onOpen(it) }
    }

    /** Pins for the current open incidents. Incidents that left the list stop being followed. */
    suspend fun onOpen(open: List<Incident>) {
        val pins = store ?: return
        lock.withLock {
            val ids = open.map { it.id.value }.toSet()
            tracked.keys.retainAll(ids)
            for (incident in open) pinLocked(pins, incident)
        }
    }

    /** Forgets [incidentId] and removes the window pin that the manager knows for it. */
    suspend fun onIncidentDeleted(incidentId: Long) {
        val pins = store ?: return
        lock.withLock {
            val known = tracked.remove(incidentId)?.pinId ?: return
            guarded { pins.unpin(known) }
        }
    }

    /** The window that the manager pinned for [incidentId], or null. For tests and diagnostics. */
    suspend fun windowOf(incidentId: Long): LongRange? = lock.withLock {
        tracked[incidentId]?.takeIf { it.pinId != null }?.let { it.fromMs..it.toMs }
    }

    private suspend fun pinLocked(pins: IncidentPinStore, incident: Incident) {
        val id = incident.id.value
        val state = tracked.getOrPut(id) {
            if (tracked.size >= MAX_TRACKED) tracked.remove(tracked.keys.first())
            Tracked(pinId = null, fromMs = Long.MAX_VALUE, toMs = Long.MIN_VALUE, evidence = LinkedHashSet())
        }
        val seqs = incident.signals.flatMap { it.evidenceSeqs }.distinct().filter { it !in state.evidence }
        if (seqs.isNotEmpty() && guarded { pins.pinEvidence(id, seqs) }) {
            for (seq in seqs) {
                if (state.evidence.size >= MAX_EVIDENCE) state.evidence.remove(state.evidence.first())
                state.evidence += seq
            }
        }
        if (incident.verdict.code < Verdict.WORTH_A_LOOK.code) return
        val from = minOf(state.fromMs, saturatingSub(incident.startEpochMs, WINDOW_MARGIN_MS).coerceAtLeast(0L))
        val to = maxOf(state.toMs, saturatingAdd(incident.endEpochMs, WINDOW_MARGIN_MS))
        val old = state.pinId
        if (old != null && from == state.fromMs && to == state.toMs) return
        var newId = 0L
        if (!guarded { newId = pins.pinWindow(id, from, to) }) return
        state.pinId = newId
        state.fromMs = from
        state.toMs = to
        if (old != null && old != newId) guarded { pins.unpin(old) }
    }

    /** Runs [block]; returns false and counts the failure when it throws. */
    private suspend fun guarded(block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        failed.incrementAndGet()
        false
    }

    private fun saturatingAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private fun saturatingSub(a: Long, b: Long): Long = if (a < Long.MIN_VALUE + b) Long.MIN_VALUE else a - b

    companion object {
        /** The margin before the first and after the last activity of an incident window. */
        const val WINDOW_MARGIN_MS: Long = 10L * 60 * 1_000

        /** The most incidents that the manager follows at a time. */
        const val MAX_TRACKED: Int = 512

        /** The most evidence events that the manager remembers per incident. */
        const val MAX_EVIDENCE: Int = 4_096
    }
}
