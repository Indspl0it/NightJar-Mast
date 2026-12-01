package dev.nightjar.mast.app.wiring.capabilities

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryFirewallPort
import java.util.Optional

/**
 * The telemetry firewall of the root bridge: reject rules by app uid in the NightJar telemetry
 * chain. The bridge uses the chain of the boot module, or makes the chain itself without it.
 *
 * - Port not bound: not provided.
 * - No root: it needs root.
 * - Bridge not connected: it waits for the bridge. It is never usable then.
 * - Else it is available, also without the boot module.
 *
 * @param bound True when the app binds the bridge firewall port in this build.
 */
class BridgeFirewallControls(private val bound: Boolean) : ControlMechanism {
    override val id: String = "control_bridge_firewall"

    override val capabilities: Set<CapabilityId> = setOf(CapabilityId("ctl.firewall.egress"))

    override fun claims(facts: ControlFacts): Map<CapabilityId, Availability> {
        val claim = when {
            !bound -> ControlClaims.NOT_PROVIDED
            !facts.rootGranted -> ControlClaims.NEEDS_ROOT
            !facts.bridgeUp -> ControlClaims.waiting(ControlReasons.BRIDGE_NOT_CONNECTED)
            else -> ControlClaims.AVAILABLE
        }
        return capabilities.associateWith { claim }
    }
}

/** The control mechanisms of the telemetry firewall. */
@Module
@InstallIn(SingletonComponent::class)
object FirewallControlModule {
    @Provides
    @IntoSet
    fun telemetryFirewallControls(port: Optional<TelemetryFirewallPort>): ControlMechanism =
        BridgeFirewallControls(bound = port.isPresent)
}
