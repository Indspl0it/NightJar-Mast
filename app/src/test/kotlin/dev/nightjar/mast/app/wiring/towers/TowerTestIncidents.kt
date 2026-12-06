package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence

/** A finding of signal class [signalClass] with signal key [signalKey] on [cellKey] (or on no cell). Synthetic data. */
internal fun testFinding(
    signalClass: SignalClass,
    signalKey: String,
    cellKey: String?,
    tsEpochMs: Long = 1_000L,
): Finding = Finding(
    analyzerId = "test_analyzer",
    analyzerVersion = 1,
    sim = SimSlot(0),
    rawSeverity = RawSeverity.HIGH,
    signalClass = signalClass,
    incidentType = IncidentType.UNTRUSTED_TOWER,
    reason = "reason_test",
    signalKey = signalKey,
    phenomenon = "test_phenomenon",
    tags = emptyList(),
    clusterKey = Finding.NO_CLUSTER,
    evidenceSeqs = listOf(1L),
    gatesEvaluated = emptyList(),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = cellKey?.let { CellKeys.toProto(it) },
    tsElapsedNs = 0L,
    tsEpochMs = tsEpochMs,
)

/** An incident with [verdict] that lists [cells] and holds [signals]. Synthetic data. */
internal fun testIncident(
    verdict: Verdict,
    cells: List<String>,
    signals: List<Finding>,
    id: Long = 0L,
    startMs: Long = 1_000L,
): Incident = Incident(
    id = IncidentId(id),
    type = IncidentType.UNTRUSTED_TOWER,
    verdict = verdict,
    verdictBeforeGates = verdict,
    sims = setOf(SimSlot(0)),
    cells = cells.mapNotNull { CellKeys.toProto(it) },
    startNs = 0L,
    endNs = 0L,
    startEpochMs = startMs,
    endEpochMs = startMs,
    open = false,
    foldCount = 1,
    signals = signals,
    gatesApplied = emptySet(),
    actionsTaken = emptyList(),
    userVerdict = UserVerdict.NONE,
    reviewed = false,
)
