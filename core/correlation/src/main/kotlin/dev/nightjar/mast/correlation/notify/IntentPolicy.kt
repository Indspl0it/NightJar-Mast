package dev.nightjar.mast.correlation.notify

import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.correlation.incident.IncidentEvent
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.types.IncidentTypeCard
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** The kind of a notification intent. */
public enum class IntentKind(public val key: String) {
    /** A heads-up notification: Threat. */
    HEADS_UP("heads_up"),

    /** A silent notification: Suspicious, or a Threat inside the heads-up limit. */
    SILENT("silent"),

    /** The incident behind an earlier notification closed. */
    BACK_TO_NORMAL("back_to_normal"),
}

/**
 * One request to the notification engine.
 *
 * @property kind the kind.
 * @property incidentId the incident.
 * @property sim the SIM slot of the incident, or [SimSlot.DEVICE].
 * @property simLabel the label of the SIM, from [SimLabels].
 * @property towerKey the string key that names the tower in plain words, from [TowerDescriber].
 * @property clusterKey the tower cluster key that [towerKey] describes, or null when not known.
 * @property titleKey the string key of the incident-type title.
 * @property action the one action of the intent: the default action name of the incident type, or
 *   [IncidentTypeCard.NO_ACTION].
 * @property verdict the verdict of the incident.
 * @property limited true when a Threat became [IntentKind.SILENT] because of the heads-up
 *   limit of its SIM.
 * @property atMs when the policy made the intent, in wall-clock milliseconds.
 * @property incidentType the incident type, or null for an intent that a caller made without it.
 *   The type of an incident that no type card feeds is only here, not in [titleKey].
 */
public data class NotificationIntent(
    public val kind: IntentKind,
    public val incidentId: IncidentId,
    public val sim: SimSlot,
    public val simLabel: String,
    public val towerKey: String,
    public val clusterKey: String?,
    public val titleKey: String,
    public val action: String,
    public val verdict: Verdict,
    public val limited: Boolean,
    public val atMs: Long,
    public val incidentType: IncidentType? = null,
) {
    init {
        require(simLabel.isNotBlank() && towerKey.isNotBlank() && titleKey.isNotBlank()) {
            "An intent needs a SIM label, a tower key and a title key."
        }
        require(action.isNotBlank()) { "An intent carries exactly one action." }
        require(kind == IntentKind.BACK_TO_NORMAL || verdict != Verdict.INFO) { "Info never notifies." }
    }
}

/** Gives the label of a SIM slot. */
public fun interface SimLabels {
    public fun labelOf(sim: SimSlot): String

    public companion object {
        /** The default labels: `sim_1`, `sim_2` and so on, and `device` for device-wide incidents. */
        public val DEFAULT: SimLabels = SimLabels { sim -> if (sim.isDevice) "device" else "sim_${sim.index + 1}" }
    }
}

/** Gives the string key that names a tower cluster in plain words. */
public fun interface TowerDescriber {
    public fun describe(clusterKey: String?): String

    public companion object {
        /** The key of a known tower cluster. */
        public const val KNOWN_KEY: String = "notify_tower_known"

        /** The key of a tower whose cluster is not known. */
        public const val UNKNOWN_KEY: String = "notify_tower_unknown"

        /** The default: one key for a known cluster and one for an unknown one. */
        public val DEFAULT: TowerDescriber = TowerDescriber { key -> if (key == null) UNKNOWN_KEY else KNOWN_KEY }
    }
}

/**
 * Decides which incident changes deserve a notification, and of which kind.
 *
 * Rules:
 * - Threat gives [IntentKind.HEADS_UP], Suspicious gives [IntentKind.SILENT], Info gives
 *   nothing.
 * - Only an opened incident or a verdict rise gives an intent. A folded repeat and any other update
 *   give nothing.
 * - At most one heads-up per SIM in [HEADS_UP_WINDOW_MS]. A Threat inside that time gives a
 *   silent intent. Each SIM (and the device) has its own limit. The edge is inclusive: a heads-up
 *   exactly 30 min after the last one is allowed.
 * - When an incident that gave a heads-up or silent intent closes, a back-to-normal intent follows
 *   for its SIM, once.
 * - Every intent carries the SIM label, the tower key, the title key of the incident type and the
 *   default action of the type. An incident without a type card uses [OTHER_TITLE_KEY] and no
 *   action.
 *
 * Thread-safe.
 */
public class IntentPolicy(
    private val clock: WallClock,
    private val simLabels: SimLabels = SimLabels.DEFAULT,
    private val towers: TowerDescriber = TowerDescriber.DEFAULT,
    private val maxNotified: Int = DEFAULT_MAX_NOTIFIED,
    /**
     * The clock of the heads-up limit, in milliseconds that only go forward (the time since boot).
     * The wall clock can jump back (a network time update, also from a fake cell, or the user), and
     * the limit must hold through that. The default reads the wall clock, for callers that have no
     * monotonic clock.
     */
    private val limitClock: () -> Long = { clock.nowMs() },
) {
    init {
        require(maxNotified >= 1) { "At least one notified incident must fit: $maxNotified" }
    }

    private val lock = Any()
    private val lastHeadsUp = HashMap<SimSlot, Long>()

    // Incidents that gave a heads-up or silent intent and are not closed, with what the
    // back-to-normal intent needs. In insertion order, so the oldest goes first at the limit.
    private val notified = LinkedHashMap<IncidentId, NotificationIntent>()
    private val intents = MutableSharedFlow<NotificationIntent>(extraBufferCapacity = BUFFER)

    /** The intents, as they are made. Hot, no replay. */
    public fun intents(): SharedFlow<NotificationIntent> = intents.asSharedFlow()

    /** Collects [events] and publishes the intents until the flow ends or the caller is cancelled. */
    public suspend fun run(events: Flow<IncidentEvent>) {
        events.collect { event -> onEvent(event).forEach { intents.emit(it) } }
    }

    /** The intents for [event], in order: a new notification first, then a back-to-normal. */
    public fun onEvent(event: IncidentEvent): List<NotificationIntent> = synchronized(lock) {
        val update = event.update
        val incident = update.incident
        val now = clock.nowMs()
        val sim = incident.sims.singleOrNull() ?: incident.sims.minByOrNull { it.index } ?: SimSlot.DEVICE
        val out = ArrayList<NotificationIntent>(2)
        val raised = update.raisedVerdict && !event.folded
        if (raised && incident.verdict != Verdict.INFO) {
            val kindAndLimit = kindFor(incident.verdict, sim, limitClock())
            val intent = intent(kindAndLimit.first, event, sim, now, limited = kindAndLimit.second)
            out += intent
            notified.remove(incident.id)
            notified[incident.id] = intent
            while (notified.size > maxNotified) notified.remove(notified.keys.first())
        }
        if (update.change == IncidentChange.CLOSED) {
            val earlier = notified.remove(incident.id)
            if (earlier != null) {
                out += intent(IntentKind.BACK_TO_NORMAL, event, earlier.sim, now, limited = false)
            }
        }
        out
    }

    private fun kindFor(verdict: Verdict, sim: SimSlot, now: Long): Pair<IntentKind, Boolean> {
        if (verdict != Verdict.LIKELY_ATTACK) return IntentKind.SILENT to false
        val last = lastHeadsUp[sim]
        // A clock that went back (now before the last heads-up) keeps the limit: the window starts
        // again at now, so a clock jump never opens a stream of heads-ups.
        if (last != null && now < last) {
            lastHeadsUp[sim] = now
            return IntentKind.SILENT to true
        }
        if (last != null && now - last < HEADS_UP_WINDOW_MS) return IntentKind.SILENT to true
        lastHeadsUp[sim] = now
        return IntentKind.HEADS_UP to false
    }

    private fun intent(
        kind: IntentKind,
        event: IncidentEvent,
        sim: SimSlot,
        now: Long,
        limited: Boolean,
    ): NotificationIntent {
        val card = event.card
        return NotificationIntent(
            kind = kind,
            incidentId = event.update.incident.id,
            sim = sim,
            simLabel = simLabels.labelOf(sim),
            towerKey = towers.describe(event.clusterKey),
            clusterKey = event.clusterKey,
            titleKey = card?.titleKey ?: OTHER_TITLE_KEY,
            action = card?.defaultAction ?: IncidentTypeCard.NO_ACTION,
            verdict = event.update.incident.verdict,
            limited = limited,
            atMs = now,
            incidentType = event.update.incident.type,
        )
    }

    public companion object {
        /** At most one heads-up per SIM in this time: 30 min. */
        public const val HEADS_UP_WINDOW_MS: Long = 30L * 60L * 1000L

        /** The title key of an incident that no type card feeds. */
        public const val OTHER_TITLE_KEY: String = "incident_type_other_title"

        public const val DEFAULT_MAX_NOTIFIED: Int = 256
        private const val BUFFER = 64
    }
}
