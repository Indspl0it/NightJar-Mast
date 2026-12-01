package dev.nightjar.mast.store.api

import dev.nightjar.mast.core.api.model.policy.JournalState

// Synthetic rows for the fake tests. Test network 001-01 only, no real identifiers.

internal fun sim(hash: String = "hash-a") =
    SimRow(iccidHash = hash, iccidTail = "0001", homePlmn = "001-01", chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0)

internal fun event(seq: Long, tsMs: Long, simId: Long? = null, type: Int = 1, bootId: String = "boot-1", cellKey: String? = null) =
    EventRow(
        bootId = bootId,
        source = 1,
        seq = seq,
        tsElapsedNs = tsMs * 1_000_000,
        tsMs = tsMs,
        simId = simId,
        confidence = 0,
        backend = "qualcomm",
        type = type,
        schemaVersion = 1,
        payload = Blob.of(byteArrayOf(seq.toByte())),
        cellKey = cellKey,
    )

internal fun incident(openedMs: Long = 100, lastMs: Long = 200, signature: String = "sig", state: String = IncidentState.OPEN) =
    IncidentRow(
        kind = "forced_2g",
        verdict = Verdict.WORTH_A_LOOK,
        verdictMax = Verdict.WORTH_A_LOOK,
        verdictPreGate = Verdict.WORTH_A_LOOK,
        state = state,
        signatureHash = signature,
        openedMs = openedMs,
        lastMs = lastMs,
        ruleVersion = "1",
    )

internal fun finding(tsMs: Long, incidentId: Long? = null, replayRunId: Long? = null, signal: String = "downgrade") =
    FindingRow(
        incidentId = incidentId,
        analyzerId = "network_downgrade",
        analyzerVersion = 1,
        analyzerOrigin = "bundled",
        signalId = signal,
        severity = "medium",
        strength = "medium",
        reasonKey = "reason",
        tsMs = tsMs,
        gatesEvaluated = "[]",
        replayRunId = replayRunId,
    )

internal fun sample(tsMs: Long, simId: Long) = CellSampleRow(tsMs = tsMs, simId = simId, netType = "lte", screenOn = true)

internal fun fix(tsMs: Long) = LocationFixRow(tsMs = tsMs, lat = 0.0, lon = 0.0, provider = "gps", moving = false)

internal fun neighbours(tsMs: Long, simId: Long) = NeighbourReportRow(tsMs = tsMs, simId = simId, neighbours = Blob.EMPTY)

internal fun journal(txnId: String, begunMs: Long, state: String = JournalState.BEGUN.key, feature: String = "block_2g") =
    JournalRow(
        txnId = txnId,
        featureId = feature,
        actionId = "set",
        mechanism = "framework",
        target = "allowed_network_types",
        state = state,
        trigger = "preset",
        begunMs = begunMs,
    )
