package dev.nightjar.mast.policy.triggers.incident

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.model.FeatureValue
import dev.nightjar.mast.policy.model.Overlay
import dev.nightjar.mast.policy.model.OverlayEnd
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One reactive overlay that an incident started.
 *
 * @property id The overlay ID. Unique among the active reactive overlays.
 * @property feature The protection.
 * @property sim The SIM, or null for a device-wide protection.
 * @property incidentId The incident that started the overlay.
 * @property startMs The wall-clock start time, in milliseconds since the Unix epoch.
 */
data class ReactiveOverlay(
    val id: String,
    val feature: ReactiveFeature,
    val sim: SimSlot?,
    val incidentId: IncidentId,
    val startMs: Long,
) {
    init {
        require(feature.perSim == (sim != null)) { "A per-SIM protection needs a SIM, and a device-wide one has none." }
        require(sim == null || !sim.isDevice) { "A per-SIM overlay needs a real SIM slot." }
    }

    /**
     * True at [nowMs] when the overlay applies: it has started, and it is not older than
     * [IncidentOverlays.MAX_AGE_MS]. A missed "back to normal" cannot keep it forever.
     */
    fun activeAt(nowMs: Long): Boolean = nowMs >= startMs && nowMs - startMs < IncidentOverlays.MAX_AGE_MS

    /** The overlay for the merge: the feature set to on, for [sim] or for every SIM. */
    fun toOverlay(): Overlay = Overlay(
        id = id,
        sourceTrigger = SOURCE_TRIGGER,
        sim = sim,
        startMs = startMs,
        end = OverlayEnd.WhileTriggerActive,
        values = mapOf(feature.featureKey to FeatureValue.On),
    )

    companion object {
        /** The source trigger name of every reactive overlay in the merge. */
        const val SOURCE_TRIGGER: String = "incident"
    }
}

/** What happened to one protection for one incident report. */
sealed interface Reaction {
    val feature: ReactiveFeature
    val sim: SimSlot?

    /** The overlay was created. */
    data class Planned(val overlay: ReactiveOverlay) : Reaction {
        override val feature: ReactiveFeature get() = overlay.feature
        override val sim: SimSlot? get() = overlay.sim
    }

    /** Nothing happened, for [reason]. */
    data class Skipped(
        override val feature: ReactiveFeature,
        override val sim: SimSlot?,
        val reason: ReactionSkip,
    ) : Reaction
}

/**
 * Turns incident reports from the correlator into reactive overlays and keeps the active ones.
 * The policy adds [overlaysAt] to the merge inputs; the merge decides the effect (a user override
 * or a manual Lockdown wins over an overlay).
 *
 * - [onIncident] runs [IncidentReactionTable.decide] and applies each decision. A new report of the
 *   same incident (a fold, a verdict change) adds only what is new: an overlay that the incident
 *   started once is never started again for that incident.
 * - [onIncidentClosed] ("back to normal") ends the overlays of the incident.
 * - No timer ends an overlay. [overlaysAt] and [activeAt][ReactiveOverlay.activeAt] answer for the
 *   time of the call, and every incident report removes the overlays that are older than
 *   [MAX_AGE_MS].
 *
 * Durability: the overlays are in memory only. After a process kill the overlays are gone and the
 * next reconcile run puts the protections back to the level preset.
 *
 * All calls are safe from any thread.
 */
class IncidentOverlays {
    private val mutex = Mutex()

    // Guarded by mutex.
    private val overlays = LinkedHashMap<String, ReactiveOverlay>()
    private val handled = LinkedHashMap<String, IncidentId>()

    private val state = MutableStateFlow<List<ReactiveOverlay>>(emptyList())

    /** The active reactive overlays, sorted by ID. Overlays that ended leave at the next report. */
    val active: StateFlow<List<ReactiveOverlay>> = state.asStateFlow()

    /** The overlays for the merge at [nowMs]. */
    fun overlaysAt(nowMs: Long): List<Overlay> =
        state.value.filter { it.activeAt(nowMs) }.map { it.toOverlay() }

    /** Applies the decisions for [incident] in [context] and returns what happened. */
    suspend fun onIncident(incident: Incident, context: ReactionContext): List<Reaction> {
        val decisions = IncidentReactionTable.decide(incident, context)
        return mutex.withLock {
            val removed = removeOldLocked(context.nowMs)
            val out = decisions.map { apply(incident.id, it, context.nowMs) }
            if (removed || out.any { it is Reaction.Planned }) publishLocked()
            out
        }
    }

    /**
     * Ends the overlays of incident [id], because the incident is back to normal, and forgets what
     * the incident started. Returns the overlays that ended.
     */
    suspend fun onIncidentClosed(id: IncidentId, nowMs: Long): List<ReactiveOverlay> = mutex.withLock {
        removeOldLocked(nowMs)
        val ended = overlays.values.filter { it.incidentId == id }
        ended.forEach { overlays.remove(it.id) }
        handled.entries.removeAll { it.value == id }
        publishLocked()
        ended
    }

    private fun apply(incidentId: IncidentId, decision: ReactionDecision, nowMs: Long): Reaction {
        val key = handledKey(incidentId, decision)
        if (key in handled) return Reaction.Skipped(decision.feature, decision.sim, ReactionSkip.ALREADY_HANDLED)
        if (overlays.size >= MAX_OVERLAYS) return Reaction.Skipped(decision.feature, decision.sim, ReactionSkip.LIMIT)
        val overlay = ReactiveOverlay(
            id = key,
            feature = decision.feature,
            sim = decision.sim,
            incidentId = incidentId,
            startMs = nowMs,
        )
        overlays[overlay.id] = overlay
        handled.remove(key)
        handled[key] = incidentId
        while (handled.size > MAX_HANDLED) handled.remove(handled.keys.first())
        return Reaction.Planned(overlay)
    }

    private fun removeOldLocked(nowMs: Long): Boolean {
        val ended = overlays.values.filter { !it.activeAt(nowMs) && nowMs >= it.startMs }
        ended.forEach { overlays.remove(it.id) }
        return ended.isNotEmpty()
    }

    private fun publishLocked() {
        state.value = overlays.values.sortedBy { it.id }
    }

    companion object {
        /** The longest time an overlay stays when no "back to normal" comes: 24 hours. */
        const val MAX_AGE_MS: Long = 24L * 60L * 60L * 1_000L

        /** The most active reactive overlays. */
        const val MAX_OVERLAYS: Int = 128

        private const val MAX_HANDLED: Int = 512

        private fun handledKey(incidentId: IncidentId, decision: ReactionDecision): String =
            "incident:${incidentId.value}:${decision.feature.featureKey}:${decision.sim?.index ?: "all"}"
    }
}
