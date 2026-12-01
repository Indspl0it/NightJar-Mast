package dev.nightjar.mast.store.incidents

import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow

// One-to-one conversions between the public rows and the Room entities. No field is dropped or changed.

internal fun IncidentRow.toEntity() = IncidentEntity(
    id = id,
    kind = kind,
    verdict = verdict,
    verdictMax = verdictMax,
    verdictPreGate = verdictPreGate,
    state = state,
    signatureHash = signatureHash,
    primaryCellKey = primaryCellKey,
    openedMs = openedMs,
    lastMs = lastMs,
    closedMs = closedMs,
    foldCount = foldCount,
    userVerdict = userVerdict,
    userVerdictMs = userVerdictMs,
    reviewedMs = reviewedMs,
    ruleVersion = ruleVersion,
)

internal fun IncidentEntity.toRow() = IncidentRow(
    id = id,
    kind = kind,
    verdict = verdict,
    verdictMax = verdictMax,
    verdictPreGate = verdictPreGate,
    state = state,
    signatureHash = signatureHash,
    primaryCellKey = primaryCellKey,
    openedMs = openedMs,
    lastMs = lastMs,
    closedMs = closedMs,
    foldCount = foldCount,
    userVerdict = userVerdict,
    userVerdictMs = userVerdictMs,
    reviewedMs = reviewedMs,
    ruleVersion = ruleVersion,
)

internal fun IncidentCellRow.toEntity() = IncidentCellEntity(incidentId = incidentId, cellKey = cellKey, role = role)

internal fun IncidentCellEntity.toRow() = IncidentCellRow(incidentId = incidentId, cellKey = cellKey, role = role)

internal fun IncidentGateRow.toEntity() =
    IncidentGateEntity(incidentId = incidentId, gateId = gateId, firedMs = firedMs, detail = detail)

internal fun IncidentGateEntity.toRow() =
    IncidentGateRow(incidentId = incidentId, gateId = gateId, firedMs = firedMs, detail = detail)

internal fun IncidentActionRow.toEntity() = IncidentActionEntity(
    id = id,
    incidentId = incidentId,
    featureId = featureId,
    journalTxn = journalTxn,
    initiatedBy = initiatedBy,
    outcome = outcome,
    tsMs = tsMs,
)

internal fun IncidentActionEntity.toRow() = IncidentActionRow(
    id = id,
    incidentId = incidentId,
    featureId = featureId,
    journalTxn = journalTxn,
    initiatedBy = initiatedBy,
    outcome = outcome,
    tsMs = tsMs,
)

internal fun FindingRow.toEntity() = FindingEntity(
    id = id,
    incidentId = incidentId,
    analyzerId = analyzerId,
    analyzerVersion = analyzerVersion,
    analyzerOrigin = analyzerOrigin,
    signalId = signalId,
    severity = severity,
    strength = strength,
    reasonKey = reasonKey,
    simId = simId,
    cellKey = cellKey,
    tsMs = tsMs,
    gatesEvaluated = gatesEvaluated,
    replayRunId = replayRunId,
)

internal fun FindingEntity.toRow() = FindingRow(
    id = id,
    incidentId = incidentId,
    analyzerId = analyzerId,
    analyzerVersion = analyzerVersion,
    analyzerOrigin = analyzerOrigin,
    signalId = signalId,
    severity = severity,
    strength = strength,
    reasonKey = reasonKey,
    simId = simId,
    cellKey = cellKey,
    tsMs = tsMs,
    gatesEvaluated = gatesEvaluated,
    replayRunId = replayRunId,
)

internal fun FindingEvidenceRow.toEntity() = FindingEvidenceEntity(findingId = findingId, eventId = eventId, seq = seq)

internal fun FindingEvidenceEntity.toRow() = FindingEvidenceRow(findingId = findingId, eventId = eventId, seq = seq)
