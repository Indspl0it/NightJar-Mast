package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.app.wiring.readers.userMarkOf
import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.tower.TowerEvidence
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateRules
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.TowerKey
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.core.api.store.TowerStore
import java.util.concurrent.atomic.AtomicReference

/**
 * Stores the app's untrusted mark for a tower when the evidence of the incidents that name it is
 * Threat level (see `TowerStateRules.stateOfEvidence`). The mark is what makes the state stick: it
 * stays when the incident ages out, when the evidence changes, and after a restart, until the user
 * removes it.
 *
 * - A tower that has an app mark already keeps it as it is: the first area and time stay.
 * - A tower that the user marked, as trusted or untrusted, gets no app mark. The user's choice
 *   stands.
 * - A tower with a user decision row (the user took the app's mark off, or trusted the tower) is
 *   marked again only from evidence that is newer than the decision. The evidence that was there when
 *   the user decided does not bring the mark back. See [TowerEvidenceCounter.decisionTimes].
 * - The area of the mark is the GPS area of the newest sighting of the tower that has a position fix,
 *   else the tower area (network and tracking area) of its cell key, else none.
 *
 * [record] reads the alert incidents (Suspicious and Threat, never the Info incidents that flood the
 * tables) and writes once, and has no timer. The caller runs it at start, after each change of the
 * incident tables and after each change of the tower table. A change that leaves the alert incidents
 * and the user marks of the candidate towers as they were (an Info incident came or went, a tower
 * moved) ends the run before it reads any tower state. When the user removes a mark of a tower that
 * has Threat evidence, the run stores the app mark at once. It is safe to run many times: a run that
 * finds nothing new writes nothing.
 */
class TowerStateRecorder(
    private val incidents: IncidentStore,
    private val towerStates: TowerStateStore,
    private val towers: TowerStore,
    private val cells: CellStore,
    private val clock: () -> Long,
) {
    /** The fingerprint of the last run that finished, or null before the first. */
    private val lastPrint = AtomicReference<RunPrint?>(null)

    /**
     * What a run depends on: the alert incidents (see [fingerprintOf]) and the candidate towers that
     * carry a mark of the user. When the user removes a mark, the print changes and the tower is
     * checked again, with no new alert needed.
     */
    private data class RunPrint(val alerts: List<Long>, val userMarked: Set<String>)

    /** Reads the alert incidents and stores each new mark. Returns the number of marks that this run stored. */
    suspend fun record(): Int {
        val now = clock()
        val alerts = incidents.listAlerts(0L, now, MAX_INCIDENTS)
        // The count without decisions is the widest: the decisions only take evidence away.
        val widest = TowerEvidenceCounter.count(alerts)
        val candidates = widest.filterValues { isUntrusted(it) }.keys.toList()
        // Only the candidates are read: a change of the tower table that touches no candidate costs
        // no more than this read.
        val userMarked = candidates.filterTo(LinkedHashSet()) { hasUserMark(it) }
        val print = RunPrint(fingerprintOf(alerts), userMarked)
        if (print == lastPrint.get()) return 0
        val stored = store(alerts, widest, candidates, userMarked, now)
        // The print is kept only after a run that finished: a run that failed is read again.
        lastPrint.set(print)
        return stored
    }

    private suspend fun store(
        alerts: List<Incident>,
        widest: Map<String, TowerEvidence>,
        candidates: List<String>,
        userMarked: Set<String>,
        now: Long,
    ): Int {
        if (candidates.isEmpty()) return 0
        val existing = towerStates.marks(candidates)
        val decided = TowerEvidenceCounter.decisionTimes(existing.values)
        val evidence = if (decided.isEmpty()) widest else TowerEvidenceCounter.count(alerts, decided)
        var stored = 0
        for (cellKey in candidates) {
            if (hasAppMark(existing[cellKey])) continue
            if (!isUntrusted(evidence[cellKey] ?: TowerEvidence())) continue
            if (cellKey in userMarked) continue
            if (towerStates.markUntrustedByApp(cellKey, areaOf(cellKey), now)) stored++
        }
        return stored
    }

    private fun hasAppMark(mark: TowerStateMark?): Boolean = mark != null && mark.setBy == TowerStateSetter.APP

    private fun isUntrusted(evidence: TowerEvidence): Boolean =
        TowerStateRules.stateOfEvidence(evidence) == TowerState.UNTRUSTED

    /**
     * The fingerprint of [alerts]: each incident with its verdict, end time and number of signals. A
     * new alert, a changed verdict, a longer incident or a new finding changes it.
     */
    private fun fingerprintOf(alerts: List<Incident>): List<Long> = alerts.flatMap { incident ->
        listOf(incident.id.value, incident.verdict.ordinal.toLong(), incident.endEpochMs, incident.signals.size.toLong())
    }

    private suspend fun hasUserMark(cellKey: String): Boolean {
        val key = towerKeyOf(cellKey) ?: return false
        val record = towers.get(key.radio, key.mcc, key.mnc, key.area, key.cid) ?: return false
        return userMarkOf(record.trust) != null
    }

    /** The area of [cellKey]: GPS area of its newest positioned sighting, else its tower area, else null. */
    private suspend fun areaOf(cellKey: String): AreaKey? {
        val fix = cells.get(cellKey, SIGHTING_LOOKBACK).firstOrNull { it.lat != null && it.lon != null }
        val proto = CellKeys.toProto(cellKey)
        val plmn = proto?.let { "${it.mcc}-${it.mnc}" }
        val area = proto?.tac_or_lac?.toLong()?.and(UINT32_MASK)
        return AreaKey.resolve(fix?.lat, fix?.lon, plmn, area)
    }

    private fun towerKeyOf(cellKey: String): TowerKey? {
        val proto = CellKeys.toProto(cellKey) ?: return null
        val mcc = proto.mcc.toIntOrNull() ?: return null
        val mnc = proto.mnc.toIntOrNull() ?: return null
        return TowerKey(proto.net_type, mcc, mnc, proto.tac_or_lac.toLong() and UINT32_MASK, proto.cell_id)
    }

    private companion object {
        const val MAX_INCIDENTS = 500
        const val SIGHTING_LOOKBACK = 50
        const val UINT32_MASK = 0xFFFF_FFFFL
    }
}
