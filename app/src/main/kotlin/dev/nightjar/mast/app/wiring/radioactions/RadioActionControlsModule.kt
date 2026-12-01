package dev.nightjar.mast.app.wiring.radioactions

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.capabilities.ControlMechanism
import dev.nightjar.mast.app.wiring.capabilities.PortControls
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModePort
import java.util.Optional

/**
 * The control mechanisms of the radio actions in the capability registry:
 * - the hook policy table for the eSIM change confirmation (hook),
 * - airplane mode and the per-SIM radio power cycle (root),
 * - the cell avoidance: the network types of the root binder, plus the OEM cell bar where bound (root).
 */
@Module
@InstallIn(SingletonComponent::class)
object RadioActionControlsModule {
    @Provides
    @IntoSet
    fun hookPolicyControls(port: Optional<HookModePort>): ControlMechanism = PortControls(
        id = "control_hook_policy",
        capabilities = setOf(CapabilityId("ctl.esim.confirm")),
        bound = port.isPresent,
        needs = PortControls.Needs.HOOK,
    )

    @Provides
    @IntoSet
    fun radioPowerControls(): ControlMechanism = PortControls(
        // Airplane mode through the root shell, and the radio power cycle of the root binder (always bound).
        id = "control_radio_power",
        capabilities = setOf(CapabilityId("ctl.radio.power")),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )

    @Provides
    @IntoSet
    fun reselectControls(): ControlMechanism = PortControls(
        // The per-SIM radio power cycle of the root binder makes the SIM register again.
        id = "control_radio_cycle",
        capabilities = setOf(CapabilityId("ctl.reg.reselect")),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )

    @Provides
    @IntoSet
    fun cellAvoidControls(): ControlMechanism = PortControls(
        // The 2G and 3G avoidance needs only the root binder; the cell bar adds LTE and NR.
        id = "control_cell_avoid",
        capabilities = setOf(CapabilityId("ctl.cell.avoid")),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )
}
