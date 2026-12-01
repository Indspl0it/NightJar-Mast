package dev.nightjar.mast.alerts.decide

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence

/** Synthetic incidents for the decision tests. No real identifiers. */
internal object TestIncidents {
    val SIM_1 = SimSlot(0)
    val SIM_2 = SimSlot(1)

    /** A fixed wall-clock base time: 2026-11-22 09:00 UTC. */
    const val T0: Long = 1_795_338_000_000L
    const val MINUTE: Long = 60_000L

    const val SIGNAL = "downgrade_to_2g"

    fun finding(
        sim: SimSlot = SIM_1,
        signalKey: String = SIGNAL,
        tsElapsedNs: Long = 1_000L,
        type: IncidentType = IncidentType.FORCED_2G,
    ): Finding = Finding(
        analyzerId = "network_downgrade",
        analyzerVersion = 1,
        sim = sim,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.STRONG,
        incidentType = type,
        reason = "reason_downgrade",
        signalKey = signalKey,
        phenomenon = "downgrade",
        tags = listOf("downgrade"),
        clusterKey = "cluster_a",
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_HIGH,
        cellKey = null,
        tsElapsedNs = tsElapsedNs,
        tsEpochMs = T0,
    )

    fun incident(
        id: Long = 1L,
        verdict: Verdict = Verdict.LIKELY_ATTACK,
        sims: Set<SimSlot> = setOf(SIM_1),
        open: Boolean = true,
        foldCount: Int = 1,
        signals: List<Finding> = sims.map { finding(sim = it) },
        type: IncidentType = IncidentType.FORCED_2G,
    ): Incident = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = sims,
        cells = emptyList(),
        startNs = 1_000L,
        endNs = 2_000L,
        startEpochMs = T0,
        endEpochMs = T0 + 29 * MINUTE,
        open = open,
        foldCount = foldCount,
        signals = signals,
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    fun opened(incident: Incident) = IncidentUpdate(incident, IncidentChange.OPENED)

    fun raised(incident: Incident, from: Verdict) = IncidentUpdate(incident, IncidentChange.UPDATED, from)

    fun folded(incident: Incident) = IncidentUpdate(incident, IncidentChange.UPDATED, incident.verdict)

    fun closed(incident: Incident) =
        IncidentUpdate(incident.copy(open = false), IncidentChange.CLOSED, incident.verdict)
}
