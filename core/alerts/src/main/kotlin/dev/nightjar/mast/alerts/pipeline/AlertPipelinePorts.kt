package dev.nightjar.mast.alerts.pipeline

import dev.nightjar.mast.alerts.decide.AlertLogEntry
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One `notifications` row.
 *
 * @property tsMs when the decision was made, wall clock.
 * @property incidentId the incident, or null for a row that is not about one incident (a digest).
 * @property simId the SIM slot from zero, -1 for the device, or null when the incident is about
 *   more than one SIM.
 * @property kind the stored kind key, for example `heads_up` or `suppressed`.
 * @property verdict the verdict code of the incident at the time, or null.
 * @property suppressedReason the stored reason key, or null when the alert was not made quieter.
 * @property deliveredMs when the notification showed, or null when nothing showed.
 */
data class NotificationLogRow(
    val tsMs: Long,
    val incidentId: Long?,
    val simId: Long?,
    val kind: String,
    val channel: String?,
    val verdict: Int?,
    val suppressedReason: String?,
    val deliveredMs: Long? = null,
) {
    companion object {
        /** The row of one decision [entry] about [incidentId] at [tsMs]. */
        fun of(entry: AlertLogEntry, incidentId: IncidentId, tsMs: Long, deliveredMs: Long?): NotificationLogRow =
            NotificationLogRow(
                tsMs = tsMs,
                incidentId = incidentId.value,
                simId = simIdOf(entry.sims),
                kind = entry.kind.key,
                channel = entry.channel,
                verdict = entry.verdict.code,
                suppressedReason = entry.suppressedReason?.key,
                deliveredMs = deliveredMs,
            )

        /** The `sim_id` value of [sims]: the one slot (-1 for the device), or null for none or several. */
        fun simIdOf(sims: Set<SimSlot>): Long? = sims.singleOrNull()?.index?.toLong()
    }
}

/** One stored `notifications` row with its row ID and digest ID. */
data class LoggedNotification(val id: Long, val row: NotificationLogRow, val digestId: Long?)

/**
 * The `notifications` table. The app binds it to the store. A failed call throws; the pipeline
 * catches the error, counts it and goes on, so a log failure never stops an alert.
 */
interface NotificationLog {
    /** Inserts [row] and returns its row ID. */
    suspend fun insert(row: NotificationLogRow): Long

    /** Sets the delivery time of row [rowId]. Returns false when no such row exists. */
    suspend fun markDelivered(rowId: Long, deliveredMs: Long): Boolean

    /** The rows of [incidentId], oldest first. */
    suspend fun forIncident(incidentId: Long): List<LoggedNotification>

    /**
     * The rows held for the morning digest, oldest first, at most [limit]: kind `suppressed`, reason
     * `frequency`, no digest ID and no delivery time.
     */
    suspend fun heldForDigest(limit: Int): List<LoggedNotification>

    /**
     * In one transaction: inserts one row of kind `digest` at [atMs] (delivered at [atMs] when
     * [delivered] is true), and sets the ID of that row as the digest ID of the row itself and of
     * each row in [rowIds]. Returns the digest ID.
     */
    suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long
}

/**
 * Keeps the rate state of the decider ([dev.nightjar.mast.alerts.decide.RateStateCodec] text) over
 * process restarts. The app binds it to a small private file. A failed call throws; a failed load
 * starts from an empty state, which can allow one more heads-up and never hides an alert.
 */
interface AlertStateStore {
    /** The saved text, or null when nothing is saved. */
    suspend fun load(): String?

    suspend fun save(text: String)
}

/**
 * Shows one decision. The app binds it to the poster: it builds the content of [incident] and calls
 * [dev.nightjar.mast.alerts.post.AlertPoster.post]. It is called only for decisions that show
 * something (post, update and back to normal). A failure is returned as [PostResult.FAILED]; a
 * thrown error counts as a failure too.
 */
fun interface AlertPost {
    suspend fun post(decision: Decision, incident: Incident): PostResult
}
