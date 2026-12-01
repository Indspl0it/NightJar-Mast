package dev.nightjar.mast.core.api.trigger

import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.dal.api.plugin.Plugin
import kotlinx.coroutines.flow.Flow

/**
 * A condition that changes the policy while it is active, for example a time window or a place.
 *
 * While a trigger is active, the policy engine merges its [TriggerState.overlay] into the desired
 * state. A module contributes a trigger through a Hilt `@IntoSet` binding of this interface.
 *
 * @since apiLevel 1
 */
public interface Trigger : Plugin {
    /**
     * The kind of condition that this trigger watches.
     *
     * @since apiLevel 1
     */
    public val kind: TriggerKind

    /**
     * The state of this trigger. The flow emits the current state first and then each change.
     *
     * @since apiLevel 1
     */
    public fun states(): Flow<TriggerState>
}

/**
 * The kind of condition that a trigger watches.
 *
 * @since apiLevel 1
 */
public enum class TriggerKind {
    /** A time window that repeats, for example each night. */
    SCHEDULE,

    /** A place that the user marked (a geofence). */
    PLACE,

    /** A Wi-Fi network that the user marked. */
    WIFI,

    /** An open incident. */
    INCIDENT,

    /** The user started it by hand. */
    MANUAL,
}

/**
 * The feature values that an active trigger adds to the policy.
 *
 * @property values The wanted preset value for each feature ID. It has at least one entry.
 * @since apiLevel 1
 */
public data class PolicyOverlay(
    public val values: Map<String, PresetValue>,
) {
    init {
        require(values.isNotEmpty()) { "An overlay needs at least one feature value." }
        require(values.keys.none { it.isBlank() }) { "An overlay cannot have an empty feature ID." }
    }
}

/**
 * The state of one trigger.
 *
 * An inactive state has no overlay and no end time, so it never changes the policy.
 *
 * @property active True while the condition holds.
 * @property overlay The feature values to add while the trigger is active, or null when the
 *   trigger only marks the condition.
 * @property reasonKey The string resource key that tells the user why the state is what it is.
 * @property untilWallMs When the active state ends, in UTC epoch milliseconds, or null when the
 *   end is not known in advance.
 * @since apiLevel 1
 */
public data class TriggerState(
    public val active: Boolean,
    public val overlay: PolicyOverlay?,
    public val reasonKey: String,
    public val untilWallMs: Long?,
) {
    init {
        require(reasonKey.isNotBlank()) { "A trigger state needs a reason key." }
        require(untilWallMs == null || untilWallMs >= 0) { "The end time cannot be negative: $untilWallMs" }
        require(active || (overlay == null && untilWallMs == null)) {
            "An inactive trigger state has no overlay and no end time."
        }
    }

    /**
     * Returns the overlay that applies at [nowWallMs]: [overlay] while the state is active and its
     * end time is not reached, otherwise null. A late update of an expired state then cannot keep
     * the overlay in force.
     *
     * @since apiLevel 1
     */
    public fun overlayAt(nowWallMs: Long): PolicyOverlay? {
        if (!active) return null
        val until = untilWallMs
        return if (until == null || nowWallMs < until) overlay else null
    }

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns an inactive state with the reason [reasonKey].
         *
         * @since apiLevel 1
         */
        public fun inactive(reasonKey: String): TriggerState =
            TriggerState(active = false, overlay = null, reasonKey = reasonKey, untilWallMs = null)
    }
}
