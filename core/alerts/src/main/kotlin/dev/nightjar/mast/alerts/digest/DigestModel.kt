package dev.nightjar.mast.alerts.digest

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import java.time.LocalDate

/**
 * One alert held for the morning digest: a `notifications` row with the reason "frequency" and no
 * digest yet.
 *
 * @property rowId the ID of the notification log row.
 * @property closed true when the incident closed while it waited. The digest lists it as back to normal.
 * @property heldMs when the alert was held, wall clock.
 */
data class HeldItem(
    val rowId: Long,
    val incidentId: IncidentId,
    val verdict: Verdict,
    val sims: Set<SimSlot>,
    val closed: Boolean,
    val heldMs: Long,
)

/**
 * The held alerts and the record of their delivery. The alert pipeline binds it to the
 * notification log.
 */
interface DigestStore {
    /** The alerts held for the digest that no digest has listed yet, oldest first. */
    suspend fun held(): List<HeldItem>

    /**
     * Records that one digest at [atMs] took [items]: it writes the digest row and sets its digest
     * ID on each item row. [delivered] is false when the system blocked the digest notification, so
     * the items leave the held list and the log shows that nobody saw them. Returns the digest ID.
     */
    suspend fun markDigested(items: List<HeldItem>, atMs: Long, delivered: Boolean): Long
}

/**
 * One morning digest.
 *
 * @property items one item per incident (the latest held row of each), oldest first.
 * @property day the local date of the oldest item. The tap opens the timeline of this day.
 * @property atMs when the digest is posted, wall clock.
 */
data class Digest(val items: List<HeldItem>, val day: LocalDate, val atMs: Long) {
    init {
        require(items.isNotEmpty()) { "A digest with no items is not posted." }
    }
}

/** What posting one digest did. */
enum class DigestPostResult {
    /** The digest notification shows. */
    POSTED,

    /** The digest channel is blocked or notifications are off. Nothing shows. */
    BLOCKED,

    /** The system refused the post. The items stay held for the next digest. */
    FAILED,
}

/** Posts one digest notification. */
fun interface DigestSink {
    fun post(digest: Digest): DigestPostResult
}

/** What one digest run did. */
enum class DigestOutcome {
    /** No alert was held. Nothing was posted. */
    NOTHING_HELD,

    /** The digest was posted and its items were marked. */
    POSTED,

    /** The digest notification was blocked. The items were marked as not delivered. */
    BLOCKED,

    /** The post or the store failed. The items stay held for the next digest. */
    FAILED,
}

/** An inexact alarm at the digest time. */
interface DigestAlarm {
    /**
     * Sets the one digest alarm to run [onAlarm] in the window that starts at [atMs] and lasts
     * [windowMs]. A new call replaces the alarm set before.
     */
    fun set(atMs: Long, windowMs: Long, onAlarm: () -> Unit)

    /** Removes the alarm. Does nothing when no alarm is set. */
    fun cancel()
}
