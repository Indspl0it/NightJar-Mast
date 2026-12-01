package dev.nightjar.mast.correlation.incident

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict

/** The one verdict of the status screen. */
public enum class StatusVerdict {
    /** No incident needs attention. */
    ALL_CLEAR,

    /** The worst incident that counts is Suspicious. */
    WORTH_A_LOOK,

    /** The worst incident that counts is Threat. */
    LIKELY_ATTACK,
    ;

    public companion object {
        /** The status of [verdict]. Info never changes the status. */
        public fun of(verdict: Verdict): StatusVerdict = when (verdict) {
            Verdict.LIKELY_ATTACK -> LIKELY_ATTACK
            Verdict.WORTH_A_LOOK -> WORTH_A_LOOK
            Verdict.INFO -> ALL_CLEAR
        }
    }
}

/**
 * The status and the incident behind it.
 *
 * @property verdict the status verdict.
 * @property lead the incident with the worst verdict (the newest on a tie), or null when all clear.
 * @property atMs when the status was computed, in wall-clock milliseconds.
 */
public data class StatusResult(
    public val verdict: StatusVerdict,
    public val lead: IncidentId?,
    public val atMs: Long,
) {
    public companion object {
        /** The status before any incident. */
        public val ALL_CLEAR: StatusResult = StatusResult(StatusVerdict.ALL_CLEAR, lead = null, atMs = 0L)
    }
}

/**
 * Computes the status verdict from incidents.
 *
 * An incident counts when its verdict is not Info and:
 * - it is open (it had a signal within the close time, so it is current), or
 * - it is closed, the user did not review it, and it opened at most [WINDOW_MS] before now.
 *
 * The status is the worst verdict of the incidents that count, else Secure. An incident with a
 * start time after now (a wall-clock jump) counts as opened now. Stateless and thread-safe.
 */
public object StatusCalculator {
    /** How long a closed incident that the user did not review keeps the status: 24 h. */
    public const val WINDOW_MS: Long = 24L * 60L * 60L * 1000L

    /** True when [incident] counts for the status at [nowMs]. */
    public fun counts(incident: Incident, nowMs: Long): Boolean {
        if (incident.verdict == Verdict.INFO) return false
        if (incident.open) return true
        if (incident.reviewed) return false
        val age = nowMs - incident.startEpochMs
        return age <= WINDOW_MS
    }

    /** The status of [incidents] at [nowMs]. */
    public fun compute(incidents: Collection<Incident>, nowMs: Long): StatusResult {
        val lead = incidents.filter { counts(it, nowMs) }
            .maxWithOrNull(compareBy<Incident> { it.verdict.code }.thenBy { it.startEpochMs }.thenBy { it.id.value })
            ?: return StatusResult(StatusVerdict.ALL_CLEAR, lead = null, atMs = nowMs)
        return StatusResult(StatusVerdict.of(lead.verdict), lead.id, nowMs)
    }
}
