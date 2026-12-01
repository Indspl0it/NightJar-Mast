package dev.nightjar.mast.alerts.decide

import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot

/** The `kind` column of a `notifications` row. [key] is the stored value. */
enum class NotificationKind(val key: String) {
    HEADS_UP("heads_up"),
    SILENT("silent"),
    UPDATE("update"),
    BACK_TO_NORMAL("back_to_normal"),
    DIGEST("digest"),
    SUPPRESSED("suppressed"),
}

/**
 * The `suppressed_reason` column of a `notifications` row. [key] is the stored value.
 * A row has a reason only when the alert was held, removed or made quieter.
 */
enum class SuppressedReason(val key: String) {
    RATE_LIMIT("rate_limit"),
    MUTED("muted"),
    FREQUENCY("frequency"),

    /** The user turned this kind of notification off on the Notifications screen. */
    SETTING("setting"),
}

/** What releases a held alert. */
enum class HoldUntil {
    /** The next morning summary lists the item. */
    DIGEST,
}

/**
 * The one `notifications` row that a decision writes.
 *
 * @property sims the SIM slots of the incident. The pipeline maps them to the `sim_id` column.
 */
data class AlertLogEntry(
    val kind: NotificationKind,
    val channel: String?,
    val verdict: Verdict,
    val sims: Set<SimSlot>,
    val suppressedReason: SuppressedReason?,
)

/**
 * The result of one incident event. Each event gives exactly one decision.
 *
 * A decision holds no user text and no formatted time. The poster formats times with the locale
 * and the 12 or 24 hour setting of the device.
 *
 * This engine handles incident alerts only. It never holds, delays or changes any call, text
 * message or message from the network.
 */
sealed interface Decision {
    val incidentId: IncidentId

    /** The `notifications` row to write, or null when the event writes no row. */
    val log: AlertLogEntry?

    /**
     * Post a new notification for the incident, or replace the notification of the incident.
     *
     * @property supersedesHeld true when an item for this incident waits in the digest. The pipeline drops that held item, because this post replaces it.
     * @property reason why the alert is quieter than a heads-up, or null.
     */
    data class Post(
        override val incidentId: IncidentId,
        val kind: NotificationKind,
        val channel: String,
        val verdict: Verdict,
        val sims: Set<SimSlot>,
        val reason: SuppressedReason?,
        val supersedesHeld: Boolean,
    ) : Decision {
        init {
            require(kind == NotificationKind.HEADS_UP || kind == NotificationKind.SILENT) {
                "A new post is a heads-up or a silent notification: $kind"
            }
            require(kind != NotificationKind.HEADS_UP || reason == null) {
                "A heads-up has no suppressed reason."
            }
            require(sims.isNotEmpty()) { "A post names at least one SIM slot or the device." }
        }

        override val log: AlertLogEntry
            get() = AlertLogEntry(kind, channel, verdict, sims, reason)
    }

    /**
     * Update the existing notification of the incident without sound (only alert once). The
     * poster shows the fold count and the time range, for example "3 times, 14:02 to 14:31".
     *
     * @property firstEpochMs the time of the first finding, in milliseconds since the Unix epoch.
     * @property lastEpochMs the time of the last finding, on the same clock.
     */
    data class Update(
        override val incidentId: IncidentId,
        val channel: String,
        val verdict: Verdict,
        val sims: Set<SimSlot>,
        val foldCount: Int,
        val firstEpochMs: Long,
        val lastEpochMs: Long,
    ) : Decision {
        init {
            require(foldCount >= 2) { "An update shows a fold count of 2 or more: $foldCount" }
        }

        override val log: AlertLogEntry
            get() = AlertLogEntry(NotificationKind.UPDATE, channel, verdict, sims, null)
    }

    /**
     * Replace the notification of the incident with a back to normal notification. It uses the
     * same notification ID and the poster removes it after [timeoutMs].
     *
     * @property notify false when the user turned "Back to normal" off: the poster then only
     *   removes the notification of the incident, and the row is a suppressed row with the reason
     *   "setting".
     */
    data class BackToNormal(
        override val incidentId: IncidentId,
        val verdict: Verdict,
        val sims: Set<SimSlot>,
        val timeoutMs: Long = Decision.BACK_TO_NORMAL_TIMEOUT_MS,
        val notify: Boolean = true,
    ) : Decision {
        override val log: AlertLogEntry
            get() = if (notify) {
                AlertLogEntry(NotificationKind.BACK_TO_NORMAL, AlertChannelId.NORMAL, verdict, sims, null)
            } else {
                AlertLogEntry(NotificationKind.SUPPRESSED, null, verdict, sims, SuppressedReason.SETTING)
            }
    }

    /**
     * Hold the alert. Nothing is posted now.
     *
     * @property closed true when the incident closed. The digest then lists the item as back to
     *   normal.
     */
    data class Hold(
        override val incidentId: IncidentId,
        val verdict: Verdict,
        val sims: Set<SimSlot>,
        val until: HoldUntil,
        val closed: Boolean,
    ) : Decision {
        override val log: AlertLogEntry
            get() = AlertLogEntry(
                NotificationKind.SUPPRESSED,
                null,
                verdict,
                sims,
                when (until) {
                    HoldUntil.DIGEST -> SuppressedReason.FREQUENCY
                },
            )
    }

    /** Post nothing. [log] is the row to write, or null for an event that writes no row. */
    data class NoAlert(
        override val incidentId: IncidentId,
        override val log: AlertLogEntry?,
    ) : Decision {
        init {
            require(log == null || log.kind == NotificationKind.SUPPRESSED) {
                "A decision that posts nothing can only log a suppressed row."
            }
        }
    }

    companion object {
        /** A back to normal notification goes away after 4 hours. */
        const val BACK_TO_NORMAL_TIMEOUT_MS: Long = 4L * 60 * 60 * 1000
    }
}

/** One decision and the rate state to keep for the next event. */
data class DecisionResult(val decision: Decision, val state: RateState)
