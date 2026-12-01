package dev.nightjar.mast.correlation.verdict

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.correlation.signal.ClassifiedFinding
import dev.nightjar.mast.correlation.signal.MappingSource
import dev.nightjar.mast.correlation.signal.MappingStep
import dev.nightjar.mast.correlation.signal.Signal
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.Confidence

/** Cell A and cell B of one tower cluster, synthetic network 001-01. */
internal const val CELL_A: String = "lte:001-01:1:25601"
internal const val CELL_B: String = "lte:001-01:1:25602"

internal fun fired(gate: GateId): GateResult =
    GateResult(gate, fired = true, explanationKey = "gate_${gate.id}", evidence = emptyMap())

internal fun notFired(gate: GateId): GateResult =
    GateResult(gate, fired = false, explanationKey = "gate_${gate.id}", evidence = emptyMap())

/** One finding with the signal key [key], which is also its phenomenon. */
internal fun verdictFinding(
    key: String,
    signalClass: SignalClass,
    cell: String? = null,
    tags: List<String> = emptyList(),
    gates: List<GateResult> = emptyList(),
    atNs: Long = 0L,
    sim: SimSlot = SimSlot(0),
    incidentType: IncidentType = IncidentType.FORCED_2G,
    rateBased: Boolean = false,
): Finding = Finding(
    analyzerId = "analyzer_$key",
    analyzerVersion = 1,
    sim = sim,
    rawSeverity = when (signalClass) {
        SignalClass.STRONG -> RawSeverity.HIGH
        SignalClass.MEDIUM -> RawSeverity.LOW
        SignalClass.WEAK, SignalClass.CORROBORATION -> RawSeverity.INFO
    },
    signalClass = signalClass,
    incidentType = incidentType,
    reason = "reason_$key",
    signalKey = key,
    phenomenon = key,
    tags = tags,
    clusterKey = "cluster-x",
    evidenceSeqs = listOf(1L),
    gatesEvaluated = gates,
    rateBased = rateBased,
    confidence = Confidence.CONFIDENCE_HIGH,
    cellKey = cell?.let { requireNotNull(CellKeys.toProto(it)) },
    tsElapsedNs = atNs,
    tsEpochMs = 1_700_000_000_000L + atNs / 1_000_000L,
)

/** One signal of one finding. */
internal fun signalOf(finding: Finding, signalClass: SignalClass = finding.signalClass): Signal {
    val step = MappingStep(MappingSource.DEFAULT, signalClass, "test:${finding.signalKey}")
    return Signal(
        sim = finding.sim,
        phenomenon = finding.phenomenon,
        signalClass = signalClass,
        incidentType = finding.incidentType,
        members = listOf(ClassifiedFinding(finding, signalClass, step, null)),
        memberCount = 1,
        evidenceSeqs = finding.evidenceSeqs,
        droppedEvidence = 0,
        mappingPath = listOf(step),
        droppedMappingSteps = 0,
        decidingStep = step,
        firstNs = finding.tsElapsedNs,
        lastNs = finding.tsElapsedNs,
        exclusion = null,
    )
}

internal fun s(
    key: String,
    cell: String? = null,
    tags: List<String> = emptyList(),
    gates: List<GateResult> = emptyList(),
    atNs: Long = 0L,
): VerdictSignal = VerdictSignal(signalOf(verdictFinding(key, SignalClass.STRONG, cell, tags, gates, atNs)))

internal fun m(
    key: String,
    cell: String? = null,
    tags: List<String> = emptyList(),
    gates: List<GateResult> = emptyList(),
    learning: Boolean = false,
): VerdictSignal =
    VerdictSignal(signalOf(verdictFinding(key, SignalClass.MEDIUM, cell, tags, gates)), learningCapped = learning)

internal fun w(key: String, cell: String? = null): VerdictSignal =
    VerdictSignal(signalOf(verdictFinding(key, SignalClass.WEAK, cell)))
