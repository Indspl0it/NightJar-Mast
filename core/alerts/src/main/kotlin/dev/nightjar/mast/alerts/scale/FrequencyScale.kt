package dev.nightjar.mast.alerts.scale

import dev.nightjar.mast.alerts.decide.AlertDecider
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.HoldUntil
import dev.nightjar.mast.alerts.decide.MuteSet
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.RateState
import dev.nightjar.mast.alerts.settings.AlertFrequency
import dev.nightjar.mast.alerts.settings.AlertSettings
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.read.TimeSpan
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.flow.first

/**
 * The notifications of one frequency setting in the replay window.
 *
 * @property headsUp heads-up notifications (sound and pop-up).
 * @property silent silent notifications.
 * @property digests daily digest notifications. One digest lists every alert held since the last.
 */
data class ScaleCount(val headsUp: Int, val silent: Int, val digests: Int) {
    /** Every notification that would have appeared. An update or a back-to-normal replaces one. */
    val total: Int get() = headsUp + silent + digests
}

/**
 * The scale next to the frequency setting.
 *
 * @property window the replay window: the last [FrequencyScale.WINDOW_DAYS] days.
 * @property counts one count for each [AlertFrequency].
 * @property incidents the incidents replayed.
 * @property droppedIncidents incidents left out because the window held more than
 *   [FrequencyScale.MAX_INCIDENTS].
 */
data class ScaleEstimate(
    val window: TimeSpan,
    val counts: Map<AlertFrequency, ScaleCount>,
    val incidents: Int,
    val droppedIncidents: Int,
)

/**
 * Estimates, for each of Fewer, Balanced and More, how many notifications the user would have
 * received in the last 28 days.
 *
 * It replays the incidents that opened in the window through [AlertDecider], once per setting,
 * with the same rate limit state, mutes and digest time as the live engine. Each incident gives an
 * open event at its start and, when it is closed, a close event at its end, in time order. What is
 * not stored cannot be replayed:
 * - verdict raises are not stored, so an incident opens with its current verdict;
 *
 * The result is an estimate for the setting screen. It writes nothing and posts nothing.
 */
class FrequencyScale(
    private val incidents: IncidentReader,
    private val nowMs: () -> Long,
    private val zone: () -> ZoneId,
) {
    /** Replays the last 28 days with [settings] (its digest time is used) and [mutes]. */
    suspend fun estimate(settings: AlertSettings, mutes: MuteSet = MuteSet.NONE): ScaleEstimate {
        val now = nowMs().coerceAtLeast(0L)
        val window = TimeSpan((now - WINDOW_MS).coerceAtLeast(0L), now)
        val stored = incidents.incidents(window).first()
        return replay(stored, window, settings, mutes, zone())
    }

    companion object {
        const val WINDOW_DAYS: Int = 28
        const val WINDOW_MS: Long = WINDOW_DAYS * 24L * 60 * 60 * 1000
        const val MAX_INCIDENTS: Int = 5_000

        /** The pure replay behind [estimate]. */
        fun replay(
            stored: List<Incident>,
            window: TimeSpan,
            settings: AlertSettings,
            mutes: MuteSet,
            zone: ZoneId,
        ): ScaleEstimate {
            val inWindow = stored
                .filter { it.startEpochMs >= window.startMs && it.startEpochMs < window.endMs }
                .distinctBy { it.id }
                .sortedWith(compareBy({ it.startEpochMs }, { it.id.value }))
            val kept = inWindow.take(MAX_INCIDENTS)
            val events = events(kept, window.endMs)
            val counts = AlertFrequency.entries.associateWith { frequency ->
                count(events, settings.copy(frequency = frequency), mutes, zone, window.endMs)
            }
            return ScaleEstimate(window, counts, kept.size, inWindow.size - kept.size)
        }

        private class TimedUpdate(val atMs: Long, val order: Int, val update: IncidentUpdate)

        private fun events(incidents: List<Incident>, endMs: Long): List<TimedUpdate> {
            val out = ArrayList<TimedUpdate>(incidents.size * 2)
            for (incident in incidents) {
                val opened = IncidentUpdate(incident.copy(open = true), IncidentChange.OPENED)
                out += TimedUpdate(incident.startEpochMs, 0, opened)
                if (!incident.open && incident.endEpochMs < endMs) {
                    val end = maxOf(incident.endEpochMs, incident.startEpochMs)
                    val closed = IncidentUpdate(incident.copy(open = false), IncidentChange.CLOSED, incident.verdict)
                    out += TimedUpdate(end, 1, closed)
                }
            }
            // A close at the same time as an open of another incident comes after the open.
            return out.sortedWith(compareBy({ it.atMs }, { it.order }, { it.update.incident.id.value }))
        }

        private fun count(
            events: List<TimedUpdate>,
            settings: AlertSettings,
            mutes: MuteSet,
            zone: ZoneId,
            endMs: Long,
        ): ScaleCount {
            var state = RateState.EMPTY
            var headsUp = 0
            var silent = 0
            val digests = HashSet<Long>()
            for (event in events) {
                val result =
                    AlertDecider.decide(event.update, settings, state, mutes, event.atMs)
                state = result.state
                when (val decision = result.decision) {
                    is Decision.Post -> when (decision.kind) {
                        NotificationKind.HEADS_UP -> headsUp++
                        else -> silent++
                    }
                    // The close of a held alert does not make a second digest entry.
                    is Decision.Hold -> if (decision.until == HoldUntil.DIGEST && !decision.closed) {
                        val digestAt = nextDigestMs(event.atMs, settings.digestMinuteOfDay, zone)
                        // A digest after the end of the window has not been received yet.
                        if (digestAt <= endMs) digests += digestAt
                    }
                    else -> Unit
                }
            }
            return ScaleCount(headsUp, silent, digests.size)
        }

        /** The first digest time at or after [atMs], at [minuteOfDay] in [zone]. */
        internal fun nextDigestMs(atMs: Long, minuteOfDay: Int, zone: ZoneId): Long {
            val at = ZonedDateTime.ofInstant(Instant.ofEpochMilli(atMs), zone)
            val minute = minuteOfDay.coerceIn(0, AlertSettings.MINUTES_PER_DAY - 1)
            val today = at.toLocalDate().atStartOfDay(zone)
                .withHour(minute / AlertSettings.MINUTES_PER_HOUR)
                .withMinute(minute % AlertSettings.MINUTES_PER_HOUR)
            val digest = if (today.isBefore(at)) today.plusDays(1) else today
            return digest.toInstant().toEpochMilli()
        }
    }
}
