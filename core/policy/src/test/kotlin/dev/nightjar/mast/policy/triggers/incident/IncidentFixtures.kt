package dev.nightjar.mast.policy.triggers.incident

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType

/** Synthetic incidents and findings for the reactive overlay tests. Test network 001-01 only. */
internal object IncidentFixtures {
    const val NOW: Long = 1_700_000_000_000L
    val SIM0: SimSlot = SimSlot(0)
    val SIM1: SimSlot = SimSlot(1)

    fun finding(
        sim: SimSlot = SIM0,
        type: IncidentType = IncidentType.UNTRUSTED_TOWER,
        analyzerId: String = "lonesome_cell",
        signalKey: String = "lonesome_cell",
        tsEpochMs: Long = NOW - 1_000L,
        seq: Long = 1L,
    ): Finding = Finding(
        analyzerId = analyzerId,
        analyzerVersion = 1,
        sim = sim,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.STRONG,
        incidentType = type,
        reason = signalKey,
        signalKey = signalKey,
        phenomenon = "test_phenomenon",
        tags = emptyList(),
        clusterKey = if (sim.isDevice) Finding.NO_CLUSTER else "cluster_1",
        evidenceSeqs = listOf(seq),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        cellKey = null,
        tsElapsedNs = seq * 1_000L,
        tsEpochMs = tsEpochMs,
    )

    fun incident(
        id: Long = 1L,
        type: IncidentType = IncidentType.UNTRUSTED_TOWER,
        verdict: Verdict = Verdict.LIKELY_ATTACK,
        sims: Set<SimSlot> = setOf(SIM0),
        signals: List<Finding> = listOf(finding(sim = sims.first(), type = type)),
        open: Boolean = true,
    ): Incident = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = sims,
        cells = emptyList(),
        startNs = 0L,
        endNs = 1_000L,
        startEpochMs = NOW - 5_000L,
        endEpochMs = NOW - 1_000L,
        open = open,
        foldCount = signals.size.coerceAtLeast(1),
        signals = signals,
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    fun context(
        level: Level? = Level.LOCKDOWN,
        sims: List<SimSlot> = listOf(SIM0, SIM1),
        radioOffOptedIn: Boolean = true,
        nowMs: Long = NOW,
    ): ReactionContext = ReactionContext(
        levels = if (level == null) emptyMap() else sims.associateWith { level },
        radioOffOptedIn = radioOffOptedIn,
        nowMs = nowMs,
    )
}
