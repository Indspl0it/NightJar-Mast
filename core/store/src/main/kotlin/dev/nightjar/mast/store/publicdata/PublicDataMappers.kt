package dev.nightjar.mast.store.publicdata

import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.TowerRow

internal fun TowerRow.toEntity() = TowerEntity(
    id = id, packId = packId, source = source, radio = radio, mcc = mcc, mnc = mnc, area = area, cid = cid,
    lat = lat, lon = lon, rangeM = rangeM, samples = samples, srcCreatedMs = srcCreatedMs,
    srcUpdatedMs = srcUpdatedMs, firstSeenMs = firstSeenMs, lastSeenMs = lastSeenMs, trust = trust,
)

internal fun TowerEntity.toRow() = TowerRow(
    id = id, packId = packId, source = source, radio = radio, mcc = mcc, mnc = mnc, area = area, cid = cid,
    lat = lat, lon = lon, rangeM = rangeM, samples = samples, srcCreatedMs = srcCreatedMs,
    srcUpdatedMs = srcUpdatedMs, firstSeenMs = firstSeenMs, lastSeenMs = lastSeenMs, trust = trust,
)

internal fun DataPackRow.toEntity() = DataPackEntity(
    id = id, kind = kind, packKey = packKey, version = version, sha256 = sha256, sizeBytes = sizeBytes,
    signerKey = signerKey, path = path, state = state, rejectReason = rejectReason, installedMs = installedMs,
)

internal fun DataPackEntity.toRow() = DataPackRow(
    id = id, kind = kind, packKey = packKey, version = version, sha256 = sha256, sizeBytes = sizeBytes,
    signerKey = signerKey, path = path, state = state, rejectReason = rejectReason, installedMs = installedMs,
)

internal fun TileBoxRow.toEntity() = TileBoxEntity(
    id = id, west = west, south = south, east = east, north = north, zmin = zmin, zmax = zmax, kind = kind,
    cityKey = cityKey, tileCount = tileCount, doneCount = doneCount, bytes = bytes, state = state,
    createdMs = createdMs, lastUsedMs = lastUsedMs,
)

internal fun TileBoxEntity.toRow() = TileBoxRow(
    id = id, west = west, south = south, east = east, north = north, zmin = zmin, zmax = zmax, kind = kind,
    cityKey = cityKey, tileCount = tileCount, doneCount = doneCount, bytes = bytes, state = state,
    createdMs = createdMs, lastUsedMs = lastUsedMs,
)

internal fun MapRegionRow.toEntity() = MapRegionEntity(
    id = id, build = build, name = name, country = country, west = west, south = south, east = east, north = north,
    bytes = bytes, doneBytes = doneBytes, sha256 = sha256, etag = etag, state = state, pinned = pinned,
    createdMs = createdMs, lastUsedMs = lastUsedMs, fileName = fileName,
)

internal fun MapRegionEntity.toRow() = MapRegionRow(
    id = id, build = build, name = name, country = country, west = west, south = south, east = east, north = north,
    bytes = bytes, doneBytes = doneBytes, sha256 = sha256, etag = etag, state = state, pinned = pinned,
    createdMs = createdMs, lastUsedMs = lastUsedMs, fileName = fileName,
)

internal fun DownloadRow.toEntity() = DownloadEntity(
    id = id, tsMs = tsMs, jobId = jobId, purpose = purpose, host = host, path = path, method = method,
    bytesIn = bytesIn, bytesOut = bytesOut, status = status, durationMs = durationMs, regionBox = regionBox,
    blockedReason = blockedReason,
)

internal fun DownloadEntity.toRow() = DownloadRow(
    id = id, tsMs = tsMs, jobId = jobId, purpose = purpose, host = host, path = path, method = method,
    bytesIn = bytesIn, bytesOut = bytesOut, status = status, durationMs = durationMs, regionBox = regionBox,
    blockedReason = blockedReason,
)
