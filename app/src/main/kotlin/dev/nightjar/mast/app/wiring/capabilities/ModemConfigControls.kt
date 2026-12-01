package dev.nightjar.mast.app.wiring.capabilities

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId

/**
 * The modem configuration selection of the root bridge: the guarded writer selects and activates
 * a software configuration that is already on the modem.
 *
 * - No root: it needs root.
 * - Bridge not connected: it waits for the bridge. It is never usable then.
 * - Else it is available. The bridge still refuses a selection while research mode is off, and
 *   the feature is research mode only.
 */
object ModemConfigControls : ControlMechanism {
    private val SELECT = CapabilityId("ctl.pdc.select")

    override val id: String = "control_modem_config"

    override val capabilities: Set<CapabilityId> = setOf(SELECT)

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        val claim = when {
            !facts.rootGranted -> ControlClaims.NEEDS_ROOT
            !facts.bridgeUp -> ControlClaims.waiting(ControlReasons.BRIDGE_NOT_CONNECTED)
            else -> ControlClaims.AVAILABLE
        }
        return mapOf(SELECT to claim)
    }
}
