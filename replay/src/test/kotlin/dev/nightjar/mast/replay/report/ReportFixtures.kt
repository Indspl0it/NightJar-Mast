package dev.nightjar.mast.replay.report

import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.replay.engine.AnalyzerRun
import dev.nightjar.mast.replay.engine.ReplayIncident
import dev.nightjar.mast.replay.engine.ReplayResult
import dev.nightjar.mast.replay.engine.ReplayStats
import nightjar.contract.v1.Confidence

/** Synthetic incidents for the report tests. No real identifiers. */
internal object ReportFixtures {
    const val WALL_MS: Long = 1_795_000_000_000L
    const val MINUTE_NS: Long = 60_000_000_000L
    const val HOUR_NS: Long = 60L * MINUTE_NS

    fun finding(sim: SimSlot, analyzer: String = "imsi_catcher", signal: String = "forcing_reject", cluster: String = "cluster_1") = Finding(
        analyzerId = analyzer,
        analyzerVersion = 1,
        sim = sim,
        rawSeverity = RawSeverity.HIGH,
        signalClass = SignalClass.STRONG,
        incidentType = IncidentType.SIM_ID_REQUESTED,
        reason = signal,
        signalKey = signal,
        phenomenon = "test_phenomenon",
        tags = emptyList(),
        clusterKey = cluster,
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        cellKey = null,
        tsElapsedNs = 1_000L,
        tsEpochMs = WALL_MS,
    )

    fun incident(
        id: Long,
        startNs: Long,
        verdict: Verdict = Verdict.WORTH_A_LOOK,
        sims: Set<SimSlot> = setOf(SimSlot(0)),
        type: IncidentType = IncidentType.SIM_ID_REQUESTED,
        gates: Set<GateId> = emptySet(),
        signals: List<Finding> = listOf(finding(sims.first())),
        endNs: Long = startNs + MINUTE_NS,
        foldCount: Int = 1,
    ) = Incident(
        id = IncidentId(id),
        type = type,
        verdict = verdict,
        verdictBeforeGates = verdict,
        sims = sims,
        cells = emptyList(),
        startNs = startNs,
        endNs = endNs,
        startEpochMs = WALL_MS + startNs / 1_000_000L,
        endEpochMs = WALL_MS + endNs / 1_000_000L,
        open = false,
        foldCount = foldCount,
        signals = signals,
        gatesApplied = gates,
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    fun result(
        incidents: List<ReplayIncident>,
        firstNs: Long? = 0L,
        lastNs: Long? = HOUR_NS,
        analyzers: List<AnalyzerRun> = listOf(AnalyzerRun("imsi_catcher", 1, "bundled", 3L)),
    ) = ReplayResult(
        incidents = incidents,
        findings = emptyList(),
        analyzers = analyzers,
        intents = emptyList(),
        stats = ReplayStats(eventsReplayed = 10L, firstNs = firstNs, lastNs = lastNs),
        problems = listOf("One analyzer did not load."),
    )

    fun plain(vararg incidents: Incident): List<ReplayIncident> = incidents.map { ReplayIncident(it) }
}
