package dev.nightjar.mast.alerts.decide

import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One mute that the user set.
 *
 * @property signalId a verdict-model signal key, or an incident type key.
 * @property sim the SIM slot that the mute covers, or null for all SIM slots and the device.
 * @property mutedMs the start of the mute, in milliseconds since the Unix epoch.
 * @property untilMs the end of the mute, or null for a mute that lasts until the user removes it.
 */
data class Mute(
    val signalId: String,
    val sim: SimSlot?,
    val mutedMs: Long,
    val untilMs: Long?,
) {
    init {
        require(signalId.isNotBlank()) { "A mute needs a signal ID." }
        require(mutedMs >= 0) { "A mute cannot start before the epoch: $mutedMs" }
        require(untilMs == null || untilMs >= mutedMs) { "A mute cannot end before it starts." }
    }

    /** True when the mute is in force at [nowMs]. The end time is not part of the mute. */
    fun activeAt(nowMs: Long): Boolean = mutedMs <= nowMs && (untilMs == null || nowMs < untilMs)

    /** True when the mute covers [slot]. */
    fun covers(slot: SimSlot): Boolean = sim == null || sim == slot
}

/**
 * The mutes in force. The pipeline gives only the mutes that the user did not remove.
 *
 * An incident is muted only when the mutes cover all of it. A mute that covers one SIM of a
 * two-SIM incident does not mute the incident, because the other SIM still needs the alert.
 */
class MuteSet(mutes: Collection<Mute>) {
    private val mutes: List<Mute> = mutes.toList()

    /**
     * True when, at [nowMs], one of these is true:
     * - The incident type is muted for each SIM slot of the incident.
     * - Each finding of the incident has a signal key that is muted for the SIM slot of that
     *   finding.
     *
     * An incident with no findings is muted only through its type.
     */
    fun mutes(incident: Incident, nowMs: Long): Boolean {
        val active = mutes.filter { it.activeAt(nowMs) }
        if (active.isEmpty()) return false
        val typeKey = incident.type.key
        val typeMuted = incident.sims.all { slot -> active.any { it.signalId == typeKey && it.covers(slot) } }
        if (typeMuted) return true
        val counted = incident.signals
        if (counted.isEmpty()) return false
        return counted.all { finding ->
            active.any { it.signalId == finding.signalKey && it.covers(finding.sim) }
        }
    }

    companion object {
        val NONE: MuteSet = MuteSet(emptyList())
    }
}
