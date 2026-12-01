package dev.nightjar.mast.policy.triggers.incident

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * A reactive protection that an incident can start. The user opts in to it. NightJar starts no
 * other protection by itself after an incident.
 *
 * @property featureKey The feature key of the preset files and of the feature descriptor.
 * @property perSim True when the protection applies to one SIM. False for a device-wide protection.
 */
enum class ReactiveFeature(
    val featureKey: String,
    val perSim: Boolean,
) {
    /** Set airplane mode to On until the incident is back to normal. The user must opt in. */
    RADIO_OFF("radio_kill_switch", perSim = false),
}

/** Why the overlay store gives no overlay for a decision. */
enum class ReactionSkip(val reasonKey: String) {
    /** The incident already started this protection. A new report of it adds nothing. */
    ALREADY_HANDLED("policy_incident_skip_already_handled"),

    /** Too many reactive overlays are active. The overlay is not added. */
    LIMIT("policy_incident_skip_limit"),
}

/**
 * One decision of the mapper: start [feature] for one incident.
 *
 * @property feature The protection.
 * @property sim The SIM, or null for a device-wide protection.
 */
data class ReactionDecision(
    val feature: ReactiveFeature,
    val sim: SimSlot?,
)

/**
 * The inputs of the mapper besides the incident.
 *
 * @property levels The effective protection level of each SIM: Lockdown while a lockdown is active.
 *   [SimSlot.DEVICE] gives the level for a device-wide incident. A SIM that is not in the map has
 *   an unknown level, and an unknown level never starts an overlay.
 * @property radioOffOptedIn True when the user opted in to airplane mode on attack.
 * @property nowMs The wall-clock time of the decision, in milliseconds since the Unix epoch.
 */
data class ReactionContext(
    val levels: Map<SimSlot, Level>,
    val radioOffOptedIn: Boolean,
    val nowMs: Long,
)

/**
 * The rule table of the reactive protections. It is a pure function: it reads only the incident and
 * the context.
 *
 * | Protection    | Incident types | Rule                                                                  |
 * |---------------|----------------|-----------------------------------------------------------------------|
 * | Airplane mode | any type       | threat, the user opted in, and one SIM of the incident is at Lockdown |
 *
 * Rules on top of the table:
 * - An info verdict, or a closed incident, starts nothing.
 * - An unknown level never starts a protection.
 *
 * Detectors stay quiet during an emergency call through their own declared rule, so an incident
 * that reaches this table is already one that the detectors reported. The change itself passes the
 * one check of the apply path, which skips changes while a call is active.
 */
object IncidentReactionTable {

    /** The decisions for [incident] in [context], in a stable order. */
    fun decide(incident: Incident, context: ReactionContext): List<ReactionDecision> {
        if (incident.verdict == Verdict.INFO || !incident.open) return emptyList()
        return listOfNotNull(radioOff(incident, context))
    }

    private fun radioOff(incident: Incident, context: ReactionContext): ReactionDecision? {
        if (incident.verdict != Verdict.LIKELY_ATTACK || !context.radioOffOptedIn) return null
        // Only a Lockdown of one of the incident's slots starts it. Watch, Guard and unknown never do.
        val lockdown = incident.sims.any { context.levels[it] == Level.LOCKDOWN }
        if (!lockdown) return null
        return ReactionDecision(ReactiveFeature.RADIO_OFF, sim = null)
    }
}
