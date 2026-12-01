package dev.nightjar.mast.core.api.action

import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The setting that an action reads and changes: one feature on one SIM, or on the whole device.
 *
 * In files of this package the name refers to this class, not to the Kotlin annotation `Target`.
 * Other files import it by its full name.
 *
 * @property featureId The ID of the feature, for example `block_2g`.
 * @property sim The SIM slot. [SimSlot.DEVICE] means the setting applies to the whole device.
 * @since apiLevel 1
 */
public data class Target(
    public val featureId: String,
    public val sim: SimSlot,
) {
    init {
        require(featureId.isNotBlank()) { "A target needs a feature ID." }
    }
}

/**
 * The current value of a [Target], as the action read it.
 *
 * There are three cases:
 * - Present: [value] is not null.
 * - Absent: [absent] is true and [value] is null. The item does not exist.
 * - Unknown: [value] is null and [absent] is false. The action could not read the item.
 *
 * The value is in the one canonical form of the mechanism (see [CanonicalValue]). Radio-level
 * values are lower-case hexadecimal bytes, the same form as the read-back and the journal.
 *
 * @property target The setting that was read.
 * @property value The current value, or null when the item is absent or unknown.
 * @property absent True when the item does not exist.
 * @since apiLevel 1
 */
public data class ActualState(
    public val target: Target,
    public val value: String?,
    public val absent: Boolean = false,
) {
    init {
        require(!(absent && value != null)) { "An absent item cannot have a value." }
    }

    /**
     * True when the action could read the item: it is present or it is absent.
     *
     * @since apiLevel 1
     */
    public val known: Boolean
        get() = value != null || absent

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the state of a [target] that the action could not read.
         *
         * @since apiLevel 1
         */
        public fun unknown(target: Target): ActualState = ActualState(target, value = null, absent = false)
    }
}

/**
 * The value that the policy engine wants a [Target] to have.
 *
 * @property target The setting to change.
 * @property value The wanted value, in the canonical form of the mechanism (see [CanonicalValue]).
 *   The action converts the value of the policy entry to this form before it plans.
 * @property source What set the value, for example the level, an override or a trigger.
 * @since apiLevel 1
 */
public data class DesiredState(
    public val target: Target,
    public val value: String,
    public val source: String,
) {
    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the desired state of one entry of the policy engine. [encode] converts the
         * value of the entry to the canonical form of the mechanism.
         *
         * @since apiLevel 1
         */
        public fun of(entry: DesiredStateEntry, encode: (String) -> String): DesiredState =
            DesiredState(Target(entry.featureId, entry.sim), encode(entry.value), entry.source)
    }
}

/**
 * What an action declares about a change before it plans it: the mechanism and the risk flag that
 * the plan of the change carries (see [ActionPlugin.changeKind]).
 *
 * @property mechanism How the action applies the change. The journal records it.
 * @property risky True when the change can cut service.
 * @since apiLevel 1
 */
public data class ChangeKind(
    public val mechanism: String,
    public val risky: Boolean = false,
) {
    init {
        require(mechanism.isNotBlank()) { "A change kind needs a mechanism." }
    }
}

/**
 * One change that an action intends to make: from a known previous value to a new value.
 *
 * A plan knows the previous value, or that there was no item, or it says that the previous value is
 * unknown ([previousUnknown]). The guarded writer checks a known value before the write, and a
 * revert writes it back. When the current value cannot be read, the runtime still applies the change
 * with an unknown previous value and reports "old value not saved". Both values are in the canonical form of the mechanism (see
 * [CanonicalValue]), so that the expected-previous check and the read-back compare like with like.
 *
 * @property target The setting to change.
 * @property previousValue The value before the change, or null when [previousAbsent] is true.
 * @property previousAbsent True when the item does not exist before the change.
 * @property previousUnknown True when the current value could not be read. There is no value to put
 *   back, so no revert exists for this change.
 * @property newValue The value to write, in the canonical form of the mechanism.
 * @property mechanism How the action applies the change, for example a modem request or a
 *   setting. The journal records it.
 * @property risky True when the change can cut service. The journal records the flag with the
 *   change. Nothing waits for a confirmation and nothing reverts the change by itself: only the
 *   user's switch-off or Restore everything puts the old value back.
 * @since apiLevel 1
 */
public data class Plan(
    public val target: Target,
    public val previousValue: String?,
    public val previousAbsent: Boolean,
    public val newValue: String,
    public val mechanism: String,
    public val risky: Boolean = false,
    public val previousUnknown: Boolean = false,
) {
    init {
        require(previousValue != null || previousAbsent || previousUnknown) {
            "A plan needs the previous value, the fact that there was no item, or the fact that it is unknown."
        }
        require(!(previousUnknown && (previousValue != null || previousAbsent))) {
            "A plan with an unknown previous value has no previous value."
        }
        require(!(previousAbsent && previousValue != null)) {
            "A plan cannot have a previous value when there was no item."
        }
        require(previousValue != newValue) { "A plan must change the value." }
        require(mechanism.isNotBlank()) { "A plan needs a mechanism." }
    }

    /**
     * True when [actual] is the state that this plan expects before the change: same target, and
     * the same previous value or the same absence.
     *
     * @since apiLevel 1
     */
    public fun expects(actual: ActualState): Boolean =
        actual.target == target &&
            (previousUnknown || (actual.absent == previousAbsent && actual.value == previousValue))
}
