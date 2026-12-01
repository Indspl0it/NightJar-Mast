package dev.nightjar.mast.core.api.model.policy

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * One value that the policy engine wants a feature to have.
 *
 * The enforcement engine compares each entry with the current value and changes only the
 * features that differ, each in its own journal transaction.
 *
 * @property sim The SIM slot. [SimSlot.DEVICE] means the entry applies to the whole device.
 * @property featureId The ID of the feature.
 * @property value The wanted value, as the feature descriptor encodes it.
 * @property source What set the value, for example the level, an override or a trigger.
 * @property computedMs When the policy engine computed the entry, in UTC epoch milliseconds.
 * @since apiLevel 1
 */
public data class DesiredStateEntry(
    public val sim: SimSlot,
    public val featureId: String,
    public val value: String,
    public val source: String,
    public val computedMs: Long,
) {
    init {
        require(featureId.isNotEmpty()) { "A desired state entry needs a feature ID." }
    }
}
