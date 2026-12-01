package dev.nightjar.mast.app.wiring.pins

import dev.nightjar.mast.recorder.pin.IncidentPinStore
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.PinRepository

/**
 * The [IncidentPinStore] of the pin manager over the pin repository of the store, so retention
 * keeps the recorded data of each incident.
 *
 * - [pinWindow] is a window pin for all SIMs ([PinRepository.pinIncidentWindow]). The repository
 *   returns the pin that exists for the same window.
 * - [pinEvidence] gets bus sequence numbers. The store keeps events by row ID, and a sequence
 *   number is unique only per source and boot. The events of the incident are the evidence rows
 *   of its findings, which the incident store linked when it stored each finding. Of those, the
 *   events with one of the asked sequence numbers are pinned to the incident. When some asked
 *   numbers have no stored event yet (the recorder writes within a second), the found ones are
 *   pinned and the call throws, so the pin manager asks again at the next change of the incident.
 * - [unpin] removes the pin.
 *
 * Bounded: at most [MAX_FINDINGS] findings and [MAX_EVENTS] events are read for one call.
 *
 * @param pins the pin repository of the store.
 * @param findings the findings and their evidence rows.
 * @param events the stored events.
 */
class StoreIncidentPinStore(
    private val pins: PinRepository,
    private val findings: FindingDao,
    private val events: EventDao,
) : IncidentPinStore {

    override suspend fun pinWindow(incidentId: Long, fromMs: Long, toMs: Long): Long {
        require(fromMs <= toMs) { "A pin window must not end before it starts: $fromMs > $toMs" }
        return pins.pinIncidentWindow(incidentId, fromMs, toMs, simId = null)
    }

    override suspend fun pinEvidence(incidentId: Long, eventSeqs: Collection<Long>) {
        val wanted = eventSeqs.toSet()
        if (wanted.isEmpty()) return
        val linked = LinkedHashSet<Long>()
        for (finding in findings.findingsForIncident(incidentId).asSequence().take(MAX_FINDINGS)) {
            for (row in findings.evidence(finding.id)) {
                if (linked.size >= MAX_EVENTS) break
                linked += row.eventId
            }
        }
        val matched = if (linked.isEmpty()) emptyList() else events.eventsByIds(linked).filter { it.seq in wanted }
        if (matched.isNotEmpty()) pins.pinEvents(incidentId, matched.map { it.id })
        val missing = wanted - matched.map { it.seq }.toSet()
        if (missing.isNotEmpty()) {
            throw EvidenceNotStoredException(missing.size)
        }
    }

    override suspend fun unpin(pinId: Long): Boolean = pins.unpin(pinId)

    /** Some evidence events of an incident are not in the store yet. The pin manager asks again later. */
    class EvidenceNotStoredException(val missing: Int) :
        IllegalStateException("$missing evidence events of the incident are not stored yet.")

    companion object {
        /** More findings than one incident keeps. */
        const val MAX_FINDINGS: Int = 1_024

        /** The most evidence events read for one call. */
        const val MAX_EVENTS: Int = 8_192
    }
}
