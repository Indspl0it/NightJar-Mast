package dev.nightjar.mast.store.events

import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.SimRow

// Conversions between the public rows and the Room entities. Blob copies the bytes, so a caller
// can never change a stored array through a row.

internal fun SimRow.toEntity() = SimEntity(
    id = id,
    iccidHash = iccidHash,
    iccidTail = iccidTail,
    slot = slot,
    subId = subId,
    homePlmn = homePlmn,
    operatorName = operatorName,
    chipColor = chipColor,
    firstSeenMs = firstSeenMs,
    lastSeenMs = lastSeenMs,
    active = active,
)

internal fun SimEntity.toRow() = SimRow(
    id = id,
    iccidHash = iccidHash,
    iccidTail = iccidTail,
    slot = slot,
    subId = subId,
    homePlmn = homePlmn,
    operatorName = operatorName,
    chipColor = chipColor,
    firstSeenMs = firstSeenMs,
    lastSeenMs = lastSeenMs,
    active = active,
)

internal fun EventRow.toEntity() = EventEntity(
    id = id,
    bootId = bootId,
    source = source,
    seq = seq,
    tsElapsedNs = tsElapsedNs,
    tsMs = tsMs,
    simId = simId,
    confidence = confidence,
    backend = backend,
    type = type,
    schemaVersion = schemaVersion,
    payload = payload.toByteArray(),
    rawRefs = rawRefs?.toByteArray(),
    qdbRef = qdbRef,
    cellKey = cellKey,
)

internal fun EventEntity.toRow() = EventRow(
    id = id,
    bootId = bootId,
    source = source,
    seq = seq,
    tsElapsedNs = tsElapsedNs,
    tsMs = tsMs,
    simId = simId,
    confidence = confidence,
    backend = backend,
    type = type,
    schemaVersion = schemaVersion,
    payload = Blob.of(payload),
    rawRefs = rawRefs?.let { Blob.of(it) },
    qdbRef = qdbRef,
    cellKey = cellKey,
)

internal fun RawFrameRow.toEntity() = RawFrameEntity(
    id = id,
    bootId = bootId,
    rawRef = rawRef,
    tsMs = tsMs,
    codec = codec,
    logCode = logCode,
    identifierBearing = identifierBearing,
    available = available,
    bytes = bytes?.toByteArray(),
)

internal fun RawFrameEntity.toRow() = RawFrameRow(
    id = id,
    bootId = bootId,
    rawRef = rawRef,
    tsMs = tsMs,
    codec = codec,
    logCode = logCode,
    identifierBearing = identifierBearing,
    available = available,
    bytes = bytes?.let { Blob.of(it) },
)

internal fun RawSliceRow.toEntity() = RawSliceEntity(
    id = id,
    kind = kind,
    fromMs = fromMs,
    toMs = toMs,
    fileName = fileName,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    incidentId = incidentId,
    reason = reason,
    state = state,
    createdMs = createdMs,
)

internal fun RawSliceEntity.toRow() = RawSliceRow(
    id = id,
    kind = kind,
    fromMs = fromMs,
    toMs = toMs,
    fileName = fileName,
    sizeBytes = sizeBytes,
    sha256 = sha256,
    incidentId = incidentId,
    reason = reason,
    state = state,
    createdMs = createdMs,
)

internal fun PinRow.toEntity() = PinEntity(
    id = id,
    incidentId = incidentId,
    fromMs = fromMs,
    toMs = toMs,
    simId = simId,
    reason = reason,
    createdMs = createdMs,
)

internal fun PinEntity.toRow() = PinRow(
    id = id,
    incidentId = incidentId,
    fromMs = fromMs,
    toMs = toMs,
    simId = simId,
    reason = reason,
    createdMs = createdMs,
)

internal fun PinnedEventRow.toEntity() = PinnedEventEntity(incidentId = incidentId, eventId = eventId)

/**
 * Largest number of bound values in one `IN (...)` list. It stays well under the SQLite limit on
 * host variables, so long id lists are read in chunks.
 */
internal const val MAX_IN_LIST: Int = 900
