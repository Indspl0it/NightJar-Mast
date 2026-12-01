package dev.nightjar.mast.store.api

import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.core.api.model.policy.JournalState

// Rows of the control-state tables.

/** The sim id of SIM-independent and global rows in the control tables. */
const val ALL_SIMS: Long = -1

/** One `baselines` row. The key is (simId, plmn, metric, areaKey, bin). */
data class BaselineRow(
    val id: Long = 0,
    val simId: Long,
    val plmn: String,
    /** Metric key, for example "si_rereads_per_hour" or "rejects_per_hour:<class>". */
    val metric: String,
    /** Optional cell-cluster key. Empty means the whole operator. */
    val areaKey: String = "",
    /** 0 to 167 for weekday and hour, or [GLOBAL_BIN]. */
    val bin: Int,
    /** Median, MAD, EWMA and sample count. */
    val stats: Blob,
    /** "learning" or "ready". */
    val learningState: String,
    val learningDays: Int,
    val updatedMs: Long,
) {
    companion object {
        /** The bin of a baseline that ignores weekday and hour. */
        const val GLOBAL_BIN: Int = -1
    }
}

/** One `analyzer_state` row: the checkpoint of one analyzer for one SIM. */
data class AnalyzerStateRow(
    val analyzerId: String,
    /** [ALL_SIMS] for a SIM-independent analyzer. */
    val simId: Long,
    val analyzerVersion: Int,
    val state: Blob,
    val lastSeq: Long? = null,
    val checkpointMs: Long,
)

/**
 * One `analyzer_history` row: the long-lived history of one analyzer for one SIM slot. The history
 * is the part of an analyzer's memory that must outlive a restart of the phone (places, hashes, a
 * modem build). It has no sequence number and no elapsed-clock time: it stays valid across a boot.
 */
data class AnalyzerHistoryRow(
    /** The SIM slot, counted from zero, or [ALL_SIMS] for the device. */
    val simSlot: Long,
    val analyzerId: String,
    /** The version of the history format, set by the analyzer. A row of another version is not read. */
    val codecVersion: Int,
    /** The history bytes, at most [MAX_PAYLOAD_BYTES]. */
    val payload: Blob,
    val updatedAtMs: Long,
) {
    companion object {
        /** The most payload bytes of one row: 64 KiB. A larger payload is never written and never read. */
        const val MAX_PAYLOAD_BYTES: Int = 64 * 1024
    }
}

/** One `policy_state` row: one per SIM, plus [ALL_SIMS] for global. */
data class PolicyStateRow(
    val simId: Long,
    /** "watch", "guard" or "lockdown". */
    val level: String,
    val lockdownActive: Boolean = false,
    /** "one_hour", "here" or "until_stop". */
    val lockdownEndKind: String? = null,
    /** End time in ms, or a place id. */
    val lockdownEndValue: String? = null,
    val lockdownStartedMs: Long? = null,
    val updatedMs: Long,
)

/** One `policy_overrides` row: a shield override. */
data class PolicyOverrideRow(
    /** [ALL_SIMS] means all SIMs. */
    val simId: Long,
    val featureId: String,
    /** JSON value. */
    val value: String,
    val setMs: Long,
)

/** One `policy_triggers` row. */
data class PolicyTriggerRow(
    val id: Long = 0,
    /** "schedule", "geofence", "wifi", "incident" or "manual". */
    val kind: String,
    /** JSON configuration. */
    val config: String,
    /** JSON object of feature to value. */
    val overlay: String,
    val enabled: Boolean,
    val active: Boolean = false,
    val lastChangeMs: Long? = null,
)

/** One `desired_state` row: the last computed desired value of one feature for one SIM. */
data class DesiredStateRow(
    val simId: Long,
    val featureId: String,
    val value: String,
    /**
     * The merge layer that decided the value: "safety" (held back because a needed capability does
     * not work, the install level is too low or a hold applies), "lockdown", "override",
     * "overlay:<id>" or "preset".
     */
    val source: String,
    val computedMs: Long,
)

/** One `journal` row: one enforcement transaction in the write-ahead journal. */
data class JournalRow(
    /** The transaction ID as unsigned decimal text. See [dev.nightjar.mast.dal.api.plugin.TxnId.toText]. */
    val txnId: String,
    val featureId: String,
    val actionId: String,
    /** "framework", "hal", "nv", "qmi", "hook", "firewall" or "research". */
    val mechanism: String,
    /** Path, API or item. */
    val target: String,
    val simId: Long? = null,
    val prevValue: Blob? = null,
    /** True when the target did not exist before. */
    val prevAbsent: Boolean = false,
    val newValue: Blob? = null,
    val readback: Blob? = null,
    /** The `key` of a [dev.nightjar.mast.core.api.model.policy.JournalState]. */
    val state: String,
    /** "preset", "override", "trigger:<id>", "lockdown", "research" or "restore_all". */
    val trigger: String,
    val abortReason: String? = null,
    val risky: Boolean = false,
    val watchdogUntilMs: Long? = null,
    /** The ID of the transaction this one reverts, as unsigned decimal text. See [dev.nightjar.mast.dal.api.plugin.TxnId.toText]. */
    val revertOfTxn: String? = null,
    val begunMs: Long,
    val committedMs: Long? = null,
    val revertedMs: Long? = null,
)

/**
 * Checks the text fields of a journal row that the database cannot check.
 *
 * [JournalRow.txnId] and a non-null [JournalRow.revertOfTxn] must be the exact text that
 * [TxnId.toText] writes: unsigned decimal with no sign, no leading zero and no spaces. [JournalRow.state]
 * must be the `key` of a [JournalState].
 *
 * @throws IllegalArgumentException when a field is not valid.
 */
fun JournalRow.requireValid() {
    require(isCanonicalTxnText(txnId)) { "Journal txn id is not canonical unsigned decimal text: \"$txnId\"" }
    require(revertOfTxn == null || isCanonicalTxnText(revertOfTxn)) {
        "Journal revert_of_txn is not canonical unsigned decimal text: \"$revertOfTxn\""
    }
    require(JournalState.fromKey(state) != null) { "Unknown journal state key: \"$state\"" }
}

private fun isCanonicalTxnText(text: String): Boolean = TxnId.parse(text)?.toText() == text

/** One `backups` row: a partition backup. */
data class BackupRow(
    val id: Long = 0,
    /** For example "modemst1", "modemst2", "fsg" or "persist". */
    val partition: String,
    val sha256: String,
    val sizeBytes: Long,
    val tsMs: Long,
    /** App-private path. */
    val location: String,
    val modemBuild: String? = null,
    val verifiedMs: Long? = null,
    val exportedMs: Long? = null,
)
