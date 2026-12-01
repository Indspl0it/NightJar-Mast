package dev.nightjar.mast.policy.model

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * A temporary set of feature values that a trigger adds, for example "block 2G while a likely
 * attack is open". An overlay never lasts past its end condition.
 *
 * @property id The overlay ID. Unique among the active overlays.
 * @property sourceTrigger The ID of the trigger that made the overlay.
 * @property sim The SIM that the overlay is for, or null for every SIM.
 * @property startMs The wall-clock start time, in milliseconds since the Unix epoch.
 * @property end When the overlay ends.
 * @property values The feature values of the overlay, by feature key.
 */
data class Overlay(
    val id: String,
    val sourceTrigger: String,
    val sim: SimSlot?,
    val startMs: Long,
    val end: OverlayEnd,
    val values: Map<String, FeatureValue>,
) {
    init {
        require(id.isNotEmpty() && id.length <= MAX_ID_LENGTH) { "An overlay needs an ID of 1 to $MAX_ID_LENGTH characters." }
        require(values.keys.all { PresetEntry.FEATURE_KEY.matches(it) }) { "An overlay names a value that is not a feature key." }
        if (end is OverlayEnd.At) require(end.untilMs >= startMs) { "An overlay cannot end before it starts." }
    }

    /** True when the overlay applies to [sim] at [nowMs]. */
    fun activeFor(sim: SimSlot, nowMs: Long): Boolean {
        if (this.sim != null && this.sim != sim) return false
        if (nowMs < startMs) return false
        return when (end) {
            is OverlayEnd.At -> nowMs < end.untilMs
            OverlayEnd.WhileTriggerActive -> true
        }
    }

    companion object {
        const val MAX_ID_LENGTH: Int = 128
    }
}

/** The end condition of an [Overlay]. */
sealed interface OverlayEnd {
    /** The overlay ends at [untilMs] (wall clock). */
    data class At(val untilMs: Long) : OverlayEnd

    /** The overlay ends when its trigger clears. The trigger owner removes it then. */
    data object WhileTriggerActive : OverlayEnd
}
