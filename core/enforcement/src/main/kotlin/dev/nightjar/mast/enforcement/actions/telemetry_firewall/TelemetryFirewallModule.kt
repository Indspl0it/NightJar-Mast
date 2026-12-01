package dev.nightjar.mast.enforcement.actions.telemetry_firewall

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin

/**
 * Adds [TelemetryFirewallAction] to the action plug-ins. The bridge [TelemetryFirewallPort] and the
 * [TelemetryTargets] source are optional: the app binds them. Without the port the action is not
 * supported.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class TelemetryFirewallModule {
    @BindsOptionalOf
    abstract fun telemetryFirewallPort(): TelemetryFirewallPort

    @BindsOptionalOf
    abstract fun telemetryTargets(): TelemetryTargets

    @Binds
    @IntoSet
    abstract fun action(action: TelemetryFirewallAction): ActionPlugin
}
