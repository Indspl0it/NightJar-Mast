package dev.nightjar.mast.store.activity

import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationRow
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ResearchAuditRow
import dev.nightjar.mast.store.api.WipeLogRow

// Conversions between the public rows and the Room entities. Blob copies the bytes, so a caller
// can never change a stored array through a row.

internal fun NotificationRow.toEntity() = NotificationEntity(
    id = id,
    tsMs = tsMs,
    incidentId = incidentId,
    simId = simId,
    kind = kind,
    channel = channel,
    verdict = verdict,
    suppressedReason = suppressedReason,
    digestId = digestId,
    deliveredMs = deliveredMs,
)

internal fun NotificationEntity.toRow() = NotificationRow(
    id = id,
    tsMs = tsMs,
    incidentId = incidentId,
    simId = simId,
    kind = kind,
    channel = channel,
    verdict = verdict,
    suppressedReason = suppressedReason,
    digestId = digestId,
    deliveredMs = deliveredMs,
)

internal fun MuteRow.toEntity() = MuteEntity(
    id = id,
    signalId = signalId,
    simId = simId,
    mutedMs = mutedMs,
    untilMs = untilMs,
    source = source,
    unmutedMs = unmutedMs,
)

internal fun MuteEntity.toRow() = MuteRow(
    id = id,
    signalId = signalId,
    simId = simId,
    mutedMs = mutedMs,
    untilMs = untilMs,
    source = source,
    unmutedMs = unmutedMs,
)

internal fun ExportRow.toEntity() = ExportEntity(
    id = id,
    tsMs = tsMs,
    kind = kind,
    incidentIds = incidentIds,
    fromMs = fromMs,
    toMs = toMs,
    redaction = redaction,
    includesRaw = includesRaw,
    chainHead = chainHead,
    fileSha256 = fileSha256,
    sizeBytes = sizeBytes,
)

internal fun ExportEntity.toRow() = ExportRow(
    id = id,
    tsMs = tsMs,
    kind = kind,
    incidentIds = incidentIds,
    fromMs = fromMs,
    toMs = toMs,
    redaction = redaction,
    includesRaw = includesRaw,
    chainHead = chainHead,
    fileSha256 = fileSha256,
    sizeBytes = sizeBytes,
)

internal fun WipeLogRow.toEntity() = WipeLogEntity(id = id, tsMs = tsMs, scope = scope)

internal fun WipeLogEntity.toRow() = WipeLogRow(id = id, tsMs = tsMs, scope = scope)

internal fun ReplayRunRow.toEntity() = ReplayRunEntity(
    id = id,
    createdMs = createdMs,
    source = source,
    sourceRef = sourceRef,
    analyzers = analyzers,
    state = state,
    checkpoint = checkpoint?.toByteArray(),
    summary = summary,
    finishedMs = finishedMs,
)

internal fun ReplayRunEntity.toRow() = ReplayRunRow(
    id = id,
    createdMs = createdMs,
    source = source,
    sourceRef = sourceRef,
    analyzers = analyzers,
    state = state,
    checkpoint = checkpoint?.let(Blob::of),
    summary = summary,
    finishedMs = finishedMs,
)

internal fun CorpusTraceRow.toEntity() = CorpusTraceEntity(
    id = id,
    name = name,
    origin = origin,
    fileName = fileName,
    sha256 = sha256,
    labels = labels,
    importedMs = importedMs,
)

internal fun CorpusTraceEntity.toRow() = CorpusTraceRow(
    id = id,
    name = name,
    origin = origin,
    fileName = fileName,
    sha256 = sha256,
    labels = labels,
    importedMs = importedMs,
)

internal fun CorpusResultRow.toEntity() = CorpusResultEntity(
    runId = runId,
    analyzerId = analyzerId,
    analyzerVersion = analyzerVersion,
    tp = tp,
    fp = fp,
    fn = fn,
    precision = precision,
    recall = recall,
)

internal fun CorpusResultEntity.toRow() = CorpusResultRow(
    runId = runId,
    analyzerId = analyzerId,
    analyzerVersion = analyzerVersion,
    tp = tp,
    fp = fp,
    fn = fn,
    precision = precision,
    recall = recall,
)

internal fun ResearchAuditRow.toEntity() = ResearchAuditEntity(
    id = id,
    tsMs = tsMs,
    tool = tool,
    action = action,
    target = target,
    isWrite = isWrite,
    journalTxn = journalTxn,
    result = result,
)

internal fun ResearchAuditEntity.toRow() = ResearchAuditRow(
    id = id,
    tsMs = tsMs,
    tool = tool,
    action = action,
    target = target,
    isWrite = isWrite,
    journalTxn = journalTxn,
    result = result,
)
