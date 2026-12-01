package dev.nightjar.mast.alerts.decide

import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * Decides what one incident event shows to the user. The function is pure: the caller gives the
 * time and the state, and stores the state that comes back.
 *
 * Order of the checks for an event that can make a new alert:
 * 1. A muted incident gives no alert, with the reason "muted".
 * 2. An info incident gives no alert and no row, at each frequency.
 * 3. The decision table for the frequency setting.
 *
 * The decision table:
 * - Threat opened: a heads-up, unless a heads-up for each SIM of the incident came within
 *   the window (Fewer: 60 minutes, Balanced and More: 30 minutes). Then it is silent on the
 *   "suspicious" channel. A raise of the verdict to threat always gives a heads-up.
 * - Suspicious opened, or a raise to suspicious: Fewer holds it for the digest. Balanced and
 *   More post it silently on the "suspicious" channel.
 * - A new fold of a posted incident: More updates the notification silently. Fewer and Balanced
 *   post nothing.
 * - A close of an incident with a posted notification: a back to normal notification replaces
 *   it. A close of an incident that waits for the digest: the digest lists it.
 *
 * The verdict switches of the Notifications screen apply on top of the table:
 * - Threat off: a new threat gives no alert, with the reason "setting".
 * - Suspicious as digest: a new "suspicious" alert waits for the digest at each frequency.
 * - Back to normal off: the close removes the posted notification and shows no new one.
 *
 * No time of day holds an alert, so no unknown clock state can make the engine quiet.
 */
object AlertDecider {
    /** The heads-up rate limit window of Fewer. */
    const val FEWER_WINDOW_MS: Long = 60L * 60 * 1000

    /** The heads-up rate limit window of Balanced and More. */
    const val BALANCED_WINDOW_MS: Long = 30L * 60 * 1000

    /**
     * @param nowMs the current wall-clock time, in milliseconds since the Unix epoch, from the
     *   injected clock.
     */
    fun decide(
        update: IncidentUpdate,
        settings: AlertSettings,
        state: RateState,
        mutes: MuteSet,
        nowMs: Long,
    ): DecisionResult {
        require(nowMs >= 0) { "The clock gave a time before the epoch: $nowMs" }
        val current = state.pruned(nowMs)
        val incident = update.incident
        val record = current.incidents[incident.id]
        if (update.change == IncidentChange.CLOSED) return close(incident, record, current, settings.backToNormalNotify)
        if (!incident.open) {
            // An event for an incident that is closed already. The close decided its alert.
            return DecisionResult(Decision.NoAlert(incident.id, null), current)
        }
        val event = Event(
            update = update,
            frequency = settings.frequency,
            likelyAttackNotify = settings.likelyAttackNotify,
            worthALookDigest = settings.worthALookDigest,
            state = current,
            record = record,
            mutes = mutes,
            nowMs = nowMs,
        )
        val isNewAlert = if (record == null) {
            update.change == IncidentChange.OPENED || isRaise(update)
        } else {
            incident.verdict.code > record.highestVerdict.code
        }
        return when {
            isNewAlert -> newAlert(event)
            record != null && incident.foldCount > record.foldCount -> fold(event, record)
            // A repeated event, a lower verdict or no change: nothing new to show.
            else -> DecisionResult(Decision.NoAlert(incident.id, null), current)
        }
    }

    /** The rate limit window of [frequency]. */
    fun windowMs(frequency: AlertFrequency): Long = when (frequency) {
        AlertFrequency.FEWER -> FEWER_WINDOW_MS
        AlertFrequency.BALANCED, AlertFrequency.MORE -> BALANCED_WINDOW_MS
    }

    /** The inputs of one decision, after the state was pruned. */
    private class Event(
        val update: IncidentUpdate,
        val frequency: AlertFrequency,
        val likelyAttackNotify: Boolean,
        val worthALookDigest: Boolean,
        val state: RateState,
        val record: IncidentRecord?,
        val mutes: MuteSet,
        val nowMs: Long,
    ) {
        val incident: Incident get() = update.incident

        fun row(reason: SuppressedReason) =
            AlertLogEntry(NotificationKind.SUPPRESSED, null, incident.verdict, incident.sims, reason)
    }

    private fun isRaise(update: IncidentUpdate): Boolean {
        val before = update.previousVerdict ?: return false
        return update.incident.verdict.code > before.code
    }

    private fun newAlert(event: Event): DecisionResult {
        val incident = event.incident
        if (event.mutes.mutes(incident, event.nowMs)) return suppressNew(event, SuppressedReason.MUTED)
        return when (incident.verdict) {
            Verdict.INFO -> DecisionResult(Decision.NoAlert(incident.id, null), event.state)
            Verdict.LIKELY_ATTACK -> when {
                !event.likelyAttackNotify -> suppressNew(event, SuppressedReason.SETTING)
                isRateLimited(event) ->
                    post(event, NotificationKind.SILENT, AlertChannelId.WORTH, SuppressedReason.RATE_LIMIT)
                else -> post(event, NotificationKind.HEADS_UP, AlertChannelId.LIKELY, reason = null)
            }
            Verdict.WORTH_A_LOOK -> when {
                event.frequency == AlertFrequency.FEWER || event.worthALookDigest -> hold(event, HoldUntil.DIGEST)
                else -> post(event, NotificationKind.SILENT, AlertChannelId.WORTH, reason = null)
            }
        }
    }

    /**
     * True when a new threat incident must be silent: a heads-up for each SIM of the
     * incident came within the window. A raise of the verdict is never rate limited.
     */
    private fun isRateLimited(event: Event): Boolean {
        if (event.update.change != IncidentChange.OPENED) return false
        val window = windowMs(event.frequency)
        return event.incident.sims.all { slot -> inWindow(event.state, slot, window, event.nowMs) }
    }

    private fun inWindow(state: RateState, slot: SimSlot, windowMs: Long, nowMs: Long): Boolean {
        val last = state.lastHeadsUpMs[slot] ?: return false
        return RateState.distance(nowMs, last) < windowMs
    }

    /** No alert for a new event. The row gives [reason]. The record keeps an earlier delivery. */
    private fun suppressNew(event: Event, reason: SuppressedReason): DecisionResult {
        val record = event.record
        val next = remember(event, record?.delivery ?: Delivery.NONE, record?.channel)
        return DecisionResult(Decision.NoAlert(event.incident.id, event.row(reason)), next)
    }

    private fun fold(event: Event, record: IncidentRecord): DecisionResult {
        val incident = event.incident
        val id = incident.id
        val next = event.state.withRecord(record.copy(foldCount = incident.foldCount, touchedMs = event.nowMs))
        val channel = record.channel
        // Only a posted notification can show a new fold count. An info incident never posts.
        if (record.delivery != Delivery.POSTED || channel == null || incident.verdict == Verdict.INFO) {
            return DecisionResult(Decision.NoAlert(id, null), next)
        }
        val reason = when {
            event.mutes.mutes(incident, event.nowMs) -> SuppressedReason.MUTED
            event.frequency != AlertFrequency.MORE -> SuppressedReason.FREQUENCY
            else -> null
        }
        if (reason != null) return DecisionResult(Decision.NoAlert(id, event.row(reason)), next)
        val decision = Decision.Update(
            incidentId = id,
            channel = channel,
            verdict = incident.verdict,
            sims = incident.sims,
            foldCount = incident.foldCount,
            firstEpochMs = incident.startEpochMs,
            lastEpochMs = incident.endEpochMs,
        )
        return DecisionResult(decision, next)
    }

    private fun close(incident: Incident, record: IncidentRecord?, state: RateState, notify: Boolean): DecisionResult {
        val id = incident.id
        val next = state.withoutRecord(id)
        // A mute never blocks the close: it only clears what is there.
        val decision = when (record?.delivery) {
            Delivery.POSTED -> Decision.BackToNormal(id, incident.verdict, incident.sims, notify = notify)
            Delivery.HELD_DIGEST ->
                Decision.Hold(id, incident.verdict, incident.sims, HoldUntil.DIGEST, closed = true)
            Delivery.NONE, null -> Decision.NoAlert(id, null)
        }
        return DecisionResult(decision, next)
    }

    private fun post(
        event: Event,
        kind: NotificationKind,
        channel: String,
        reason: SuppressedReason?,
    ): DecisionResult {
        val incident = event.incident
        val delivery = event.record?.delivery
        val decision = Decision.Post(
            incidentId = incident.id,
            kind = kind,
            channel = channel,
            verdict = incident.verdict,
            sims = incident.sims,
            reason = reason,
            supersedesHeld = delivery == Delivery.HELD_DIGEST,
        )
        val withRecord = remember(event, Delivery.POSTED, channel)
        val next = if (kind == NotificationKind.HEADS_UP) {
            withRecord.withHeadsUp(incident.sims, event.nowMs)
        } else {
            withRecord
        }
        return DecisionResult(decision, next)
    }

    private fun hold(event: Event, until: HoldUntil): DecisionResult {
        val delivery = when (until) {
            HoldUntil.DIGEST -> Delivery.HELD_DIGEST
        }
        val incident = event.incident
        val decision = Decision.Hold(incident.id, incident.verdict, incident.sims, until, closed = false)
        return DecisionResult(decision, remember(event, delivery, channel = null))
    }

    private fun remember(event: Event, delivery: Delivery, channel: String?): RateState {
        val incident = event.incident
        val record = event.record
        val highest = if (record != null && record.highestVerdict.code > incident.verdict.code) {
            record.highestVerdict
        } else {
            incident.verdict
        }
        return event.state.withRecord(
            IncidentRecord(
                id = incident.id,
                highestVerdict = highest,
                delivery = delivery,
                channel = channel,
                foldCount = maxOf(incident.foldCount, record?.foldCount ?: 1),
                touchedMs = event.nowMs,
            ),
        )
    }
}
