package dev.nightjar.mast.store.api

// Rows of the incident and finding tables.

/** One `incidents` row. */
data class IncidentRow(
    val id: Long = 0,
    /** Incident type key, for example "forced_2g" or "info". */
    val kind: String,
    /** Current verdict after gates: see [Verdict]. */
    val verdict: Int,
    /** Highest verdict reached. */
    val verdictMax: Int,
    /** Verdict before context gates. */
    val verdictPreGate: Int,
    /** See [IncidentState]. */
    val state: String,
    /** Folding key: signal set plus tower. */
    val signatureHash: String,
    val primaryCellKey: String? = null,
    val openedMs: Long,
    val lastMs: Long,
    val closedMs: Long? = null,
    val foldCount: Int = 1,
    /** "useful" or "false_alarm". */
    val userVerdict: String? = null,
    val userVerdictMs: Long? = null,
    val reviewedMs: Long? = null,
    /** Correlation rule-set version. */
    val ruleVersion: String,
)

/** Verdict codes of [IncidentRow.verdict] and related columns. */
object Verdict {
    const val INFO: Int = 0
    const val WORTH_A_LOOK: Int = 1
    const val LIKELY_ATTACK: Int = 2
}

/** State keys of [IncidentRow.state]. */
object IncidentState {
    const val OPEN: String = "open"
    const val CLOSED: String = "closed"
}

/** One `incident_sims` row. */
data class IncidentSimRow(val incidentId: Long, val simId: Long)

/** One `incident_cells` row. */
data class IncidentCellRow(
    val incidentId: Long,
    val cellKey: String,
    /** "serving", "source", "target" or "neighbour". */
    val role: String,
)

/** One `incident_gates` row: a context gate that fired for an incident. */
data class IncidentGateRow(
    val incidentId: Long,
    /** Gate key, for example "attach_window" or "second_sim_witness". */
    val gateId: String,
    val firedMs: Long,
    /** For example the witness SIM or the learned-2G place key. */
    val detail: String? = null,
)

/** One `incident_actions` row: a protective action taken for an incident. */
data class IncidentActionRow(
    val id: Long = 0,
    val incidentId: Long,
    /** Feature or action plugin id. */
    val featureId: String,
    /** Enforcement journal transaction ID as unsigned decimal text, if any. See [dev.nightjar.mast.dal.api.plugin.TxnId.toText]. */
    val journalTxn: String? = null,
    /** "user", "policy" or "notification". */
    val initiatedBy: String,
    /** "applied", "failed", "vetoed" or "reverted". */
    val outcome: String,
    val tsMs: Long,
)

/** One `findings` row: one analyzer result. */
data class FindingRow(
    val id: Long = 0,
    val incidentId: Long? = null,
    val analyzerId: String,
    val analyzerVersion: Int,
    /** "bundled" or "local_plugin". */
    val analyzerOrigin: String,
    /** Verdict-model signal key. */
    val signalId: String,
    /** Analyzer severity. Never shown to users. */
    val severity: String,
    /** "weak", "medium" or "strong". */
    val strength: String,
    val reasonKey: String,
    val simId: Long? = null,
    val cellKey: String? = null,
    val tsMs: Long,
    /** JSON list of {gate, fired}. */
    val gatesEvaluated: String,
    /** Null for a live finding. */
    val replayRunId: Long? = null,
)

/** One `finding_evidence` row. The event id has no foreign key, because events age out. */
data class FindingEvidenceRow(val findingId: Long, val eventId: Long, val seq: Int)
