package dev.nightjar.mast.store.control

import dev.nightjar.mast.store.api.BackupRow
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.core.api.model.policy.JournalState

// Synthetic rows for the control-state DAO tests. The test network is 001-01.

internal const val TEST_PLMN = "001-01"

internal fun baseline(
    simId: Long = 1,
    metric: String = "si_rereads_per_hour",
    areaKey: String = "",
    bin: Int = 10,
    stats: ByteArray = byteArrayOf(1, 2, 3),
    learningState: String = "learning",
    updatedMs: Long = 1_000,
) = BaselineRow(
    simId = simId,
    plmn = TEST_PLMN,
    metric = metric,
    areaKey = areaKey,
    bin = bin,
    stats = Blob.of(stats),
    learningState = learningState,
    learningDays = 3,
    updatedMs = updatedMs,
)

internal fun journal(
    txnId: String,
    begunMs: Long,
    featureId: String = "block_2g",
    state: String = JournalState.BEGUN.key,
    revertOfTxn: String? = null,
) = JournalRow(
    txnId = txnId,
    featureId = featureId,
    actionId = "set_network_type",
    mechanism = "framework",
    target = "allowed_network_types",
    simId = 1,
    prevValue = Blob.of(byteArrayOf(7)),
    newValue = Blob.of(byteArrayOf(8)),
    state = state,
    trigger = "preset",
    revertOfTxn = revertOfTxn,
    begunMs = begunMs,
)

internal fun backup(partition: String, tsMs: Long) = BackupRow(
    partition = partition,
    sha256 = "0".repeat(64),
    sizeBytes = 2_097_152,
    tsMs = tsMs,
    location = "backups/$partition-$tsMs.img",
)
