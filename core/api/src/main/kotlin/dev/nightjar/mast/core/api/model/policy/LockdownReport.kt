package dev.nightjar.mast.core.api.model.policy

import dev.nightjar.mast.dal.api.plugin.SimSlot

/**
 * What a lockdown start or stop did on one SIM, by feature ID. [pending] holds items with no
 * result yet and items that wait for a call to end. All lists are empty when the change saved
 * nothing for the SIM, or when no feature changed.
 *
 * @property sim The SIM.
 * @property applied Features that the radio has now.
 * @property failed Features that did not reach the radio.
 * @property pending Features with no result yet, or that wait for a call to end.
 * @since apiLevel 1
 */
public data class LockdownReport(
    public val sim: SimSlot,
    public val applied: List<String> = emptyList(),
    public val failed: List<String> = emptyList(),
    public val pending: List<String> = emptyList(),
)
