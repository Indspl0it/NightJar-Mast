package dev.nightjar.mast.store.control

import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.BackupRow
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow

// Conversions between the public rows and the Room entities. Blob copies the bytes, so a caller
// can never change a stored array through a row.

internal fun BaselineRow.toEntity() = BaselineEntity(
    id = id,
    simId = simId,
    plmn = plmn,
    metric = metric,
    areaKey = areaKey,
    bin = bin,
    stats = stats.toByteArray(),
    learningState = learningState,
    learningDays = learningDays,
    updatedMs = updatedMs,
)

internal fun BaselineEntity.toRow() = BaselineRow(
    id = id,
    simId = simId,
    plmn = plmn,
    metric = metric,
    areaKey = areaKey,
    bin = bin,
    stats = Blob.of(stats),
    learningState = learningState,
    learningDays = learningDays,
    updatedMs = updatedMs,
)

internal fun AnalyzerStateRow.toEntity() = AnalyzerStateEntity(
    analyzerId = analyzerId,
    simId = simId,
    analyzerVersion = analyzerVersion,
    state = state.toByteArray(),
    lastSeq = lastSeq,
    checkpointMs = checkpointMs,
)

internal fun AnalyzerStateEntity.toRow() = AnalyzerStateRow(
    analyzerId = analyzerId,
    simId = simId,
    analyzerVersion = analyzerVersion,
    state = Blob.of(state),
    lastSeq = lastSeq,
    checkpointMs = checkpointMs,
)

internal fun AnalyzerHistoryRow.toEntity() = AnalyzerHistoryEntity(
    simSlot = simSlot,
    analyzerId = analyzerId,
    codecVersion = codecVersion,
    payload = payload.toByteArray(),
    updatedAtMs = updatedAtMs,
)

internal fun AnalyzerHistoryEntity.toRow() = AnalyzerHistoryRow(
    simSlot = simSlot,
    analyzerId = analyzerId,
    codecVersion = codecVersion,
    payload = Blob.of(payload),
    updatedAtMs = updatedAtMs,
)

internal fun PolicyStateRow.toEntity() = PolicyStateEntity(
    simId = simId,
    level = level,
    lockdownActive = lockdownActive,
    lockdownEndKind = lockdownEndKind,
    lockdownEndValue = lockdownEndValue,
    lockdownStartedMs = lockdownStartedMs,
    updatedMs = updatedMs,
)

internal fun PolicyStateEntity.toRow() = PolicyStateRow(
    simId = simId,
    level = level,
    lockdownActive = lockdownActive,
    lockdownEndKind = lockdownEndKind,
    lockdownEndValue = lockdownEndValue,
    lockdownStartedMs = lockdownStartedMs,
    updatedMs = updatedMs,
)

internal fun PolicyOverrideRow.toEntity() = PolicyOverrideEntity(
    simId = simId,
    featureId = featureId,
    value = value,
    setMs = setMs,
)

internal fun PolicyOverrideEntity.toRow() = PolicyOverrideRow(
    simId = simId,
    featureId = featureId,
    value = value,
    setMs = setMs,
)

internal fun PolicyTriggerRow.toEntity() = PolicyTriggerEntity(
    id = id,
    kind = kind,
    config = config,
    overlay = overlay,
    enabled = enabled,
    active = active,
    lastChangeMs = lastChangeMs,
)

internal fun PolicyTriggerEntity.toRow() = PolicyTriggerRow(
    id = id,
    kind = kind,
    config = config,
    overlay = overlay,
    enabled = enabled,
    active = active,
    lastChangeMs = lastChangeMs,
)

internal fun DesiredStateRow.toEntity() = DesiredStateEntity(
    simId = simId,
    featureId = featureId,
    value = value,
    source = source,
    computedMs = computedMs,
)

internal fun DesiredStateEntity.toRow() = DesiredStateRow(
    simId = simId,
    featureId = featureId,
    value = value,
    source = source,
    computedMs = computedMs,
)

internal fun JournalRow.toEntity() = JournalEntity(
    txnId = txnId,
    featureId = featureId,
    actionId = actionId,
    mechanism = mechanism,
    target = target,
    simId = simId,
    prevValue = prevValue?.toByteArray(),
    prevAbsent = prevAbsent,
    newValue = newValue?.toByteArray(),
    readback = readback?.toByteArray(),
    state = state,
    trigger = trigger,
    abortReason = abortReason,
    risky = risky,
    watchdogUntilMs = watchdogUntilMs,
    revertOfTxn = revertOfTxn,
    begunMs = begunMs,
    committedMs = committedMs,
    revertedMs = revertedMs,
)

internal fun JournalEntity.toRow() = JournalRow(
    txnId = txnId,
    featureId = featureId,
    actionId = actionId,
    mechanism = mechanism,
    target = target,
    simId = simId,
    prevValue = prevValue?.let(Blob::of),
    prevAbsent = prevAbsent,
    newValue = newValue?.let(Blob::of),
    readback = readback?.let(Blob::of),
    state = state,
    trigger = trigger,
    abortReason = abortReason,
    risky = risky,
    watchdogUntilMs = watchdogUntilMs,
    revertOfTxn = revertOfTxn,
    begunMs = begunMs,
    committedMs = committedMs,
    revertedMs = revertedMs,
)

internal fun BackupRow.toEntity() = BackupEntity(
    id = id,
    partition = partition,
    sha256 = sha256,
    sizeBytes = sizeBytes,
    tsMs = tsMs,
    location = location,
    modemBuild = modemBuild,
    verifiedMs = verifiedMs,
    exportedMs = exportedMs,
)

internal fun BackupEntity.toRow() = BackupRow(
    id = id,
    partition = partition,
    sha256 = sha256,
    sizeBytes = sizeBytes,
    tsMs = tsMs,
    location = location,
    modemBuild = modemBuild,
    verifiedMs = verifiedMs,
    exportedMs = exportedMs,
)
