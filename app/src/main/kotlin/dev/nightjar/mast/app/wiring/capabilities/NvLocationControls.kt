package dev.nightjar.mast.app.wiring.capabilities

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.nv_hardening.NvHardeningAction

/**
 * The location controls that the modem hardening actions give through the bridge writer:
 * - `ctl.location.mdt`: the drive-test (MDT) report block.
 * - `ctl.location.lpp`: LPP gating.
 * - `ctl.location.supl_legacy`: the legacy positioning knobs.
 *
 * A control is present when root is granted, the bridge is connected, the profile has a writable
 * modem setting, and the device data file maps the feature of the control to modem setting files.
 * A setting that takes effect at the next modem restart is a plain apply and revert like the others:
 * no control waits for a "live restore" proof.
 * The capability runner marks a control usable only when an installed action also needs it.
 */
object NvLocationControls : ControlMechanism {
    private val FEATURE_OF: Map<CapabilityId, String> = linkedMapOf(
        CapabilityId("ctl.location.mdt") to NvHardeningAction.DISABLE_MDT,
        CapabilityId("ctl.location.lpp") to NvHardeningAction.LPP_GATING,
        CapabilityId("ctl.location.supl_legacy") to NvHardeningAction.LEGACY_POSITIONING_KNOBS,
    )

    override val id: String = "control_nv_location"

    override val capabilities: Set<CapabilityId> = FEATURE_OF.keys

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        if (!facts.rootGranted) return capabilities.associateWith { ControlClaims.NEEDS_ROOT }
        if (!facts.bridgeUp) {
            return capabilities.associateWith { ControlClaims.waiting(ControlReasons.BRIDGE_NOT_CONNECTED) }
        }
        val profile = facts.profile
        return FEATURE_OF.mapValues { (_, feature) ->
            when {
                profile.writableSettings <= 0 || feature !in profile.nvFeatures ->
                    ControlClaims.unavailable(ControlReasons.PROFILE_NO_ENTRY)
                else -> ControlClaims.AVAILABLE
            }
        }
    }
}
