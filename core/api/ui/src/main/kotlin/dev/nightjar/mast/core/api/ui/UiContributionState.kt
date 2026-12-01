package dev.nightjar.mast.core.api.ui

import androidx.compose.runtime.Immutable
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * The data that a host screen gives to a [UiContribution] when it draws it.
 *
 * The host makes a new value when the data changes. A contribution reads the value and does not
 * keep it after the call.
 *
 * @property slot The slot where the host shows the contribution.
 * @property sim The SIM that the host screen shows, or [SimSlot.DEVICE] when the screen shows
 *   device-wide data.
 * @property availableCapabilities The capabilities that are available now. The host passes a
 *   read-only snapshot that does not change after the call. The host gives at
 *   least every capability in the contribution's `requires` set, because it shows the
 *   contribution only when they are all available. A contribution uses this set to hide parts
 *   that need an optional capability.
 * @since apiLevel 1
 */
@Immutable
public data class UiContributionState(
    public val slot: UiContributionSlot,
    public val sim: SimSlot,
    public val availableCapabilities: Set<CapabilityId>,
) {
    /**
     * Returns true when [capability] is available now.
     *
     * @since apiLevel 1
     */
    public fun isAvailable(capability: CapabilityId): Boolean = capability in availableCapabilities
}
