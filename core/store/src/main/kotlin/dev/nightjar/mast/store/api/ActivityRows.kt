package dev.nightjar.mast.store.api

// Rows of the activity-log tables (alerts, exports, research).

/** One `notifications` row: a notification shown, updated or suppressed. */
data class NotificationRow(
    val id: Long = 0,
    val tsMs: Long,
    val incidentId: Long? = null,
    val simId: Long? = null,
    /** "heads_up", "silent", "update", "back_to_normal", "digest" or "suppressed". */
    val kind: String,
    val channel: String? = null,
    val verdict: Int? = null,
    /** "rate_limit", "muted", "frequency" or "setting". */
    val suppressedReason: String? = null,
    /** Groups the items delivered in one digest. */
    val digestId: Long? = null,
    val deliveredMs: Long? = null,
)

/** One `mutes` row. Every mute and unmute is logged. */
data class MuteRow(
    val id: Long = 0,
    /** Signal key or incident kind. */
    val signalId: String,
    /** Null means all SIMs. */
    val simId: Long? = null,
    val mutedMs: Long,
    /** Null means until unmuted. */
    val untilMs: Long? = null,
    /** "incident", "settings" or "suggestion". */
    val source: String,
    val unmutedMs: Long? = null,
) {
    /** True when the mute is in force at [nowMs]. */
    fun activeAt(nowMs: Long): Boolean =
        mutedMs <= nowMs && unmutedMs == null && (untilMs == null || nowMs < untilMs)
}

/** One `exports` row. */
data class ExportRow(
    val id: Long = 0,
    val tsMs: Long,
    /** "evidence" or "developer". */
    val kind: String,
    /** JSON list of incident ids. */
    val incidentIds: String? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null,
    /** "default" or "unredacted". */
    val redaction: String,
    val includesRaw: Boolean = false,
    val chainHead: String? = null,
    val fileSha256: String,
    val sizeBytes: Long,
)

/** One `replay_runs` row. */
data class ReplayRunRow(
    val id: Long = 0,
    val createdMs: Long,
    /** "recorder", "qmdl_file", "pcap_file" or "corpus". */
    val source: String,
    /** Time range or file SHA-256. */
    val sourceRef: String? = null,
    /** JSON list of {id, version, origin}. */
    val analyzers: String,
    /** See [ReplayState]. */
    val state: String,
    val checkpoint: Blob? = null,
    /** JSON summary per analyzer version. */
    val summary: String? = null,
    val finishedMs: Long? = null,
)

/** State keys of [ReplayRunRow.state]. */
object ReplayState {
    const val QUEUED: String = "queued"
    const val RUNNING: String = "running"
    const val COMPLETE: String = "complete"
    const val FAILED: String = "failed"
    const val CANCELLED: String = "cancelled"
}

/** One `corpus_traces` row: a labelled trace for rule testing. */
data class CorpusTraceRow(
    val id: Long = 0,
    val name: String,
    /** For example "srsran" or "other". */
    val origin: String,
    val fileName: String,
    /** Unique. */
    val sha256: String,
    /** JSON list of {from_ms, to_ms, attack, signal_ids}. */
    val labels: String,
    val importedMs: Long,
)

/** One `corpus_results` row: the score of one analyzer version in one replay run. */
data class CorpusResultRow(
    val runId: Long,
    val analyzerId: String,
    val analyzerVersion: Int,
    val tp: Int,
    val fp: Int,
    val fn: Int,
    val precision: Double? = null,
    val recall: Double? = null,
)

/** One `research_audit` row: one action in a research tool. */
data class ResearchAuditRow(
    val id: Long = 0,
    val tsMs: Long,
    /** For example "nv_explorer", "qmi_console" or "probe". */
    val tool: String,
    val action: String,
    val target: String? = null,
    val isWrite: Boolean,
    /** The ID of the enforcement journal transaction as unsigned decimal text, if any. See [dev.nightjar.mast.dal.api.plugin.TxnId.toText]. */
    val journalTxn: String? = null,
    val result: String? = null,
)

/** One `wipe_log` row: the only record a partial wipe leaves. */
data class WipeLogRow(
    val id: Long = 0,
    val tsMs: Long,
    /** "older_than:<days>", "incident" or "all_history". */
    val scope: String,
)
