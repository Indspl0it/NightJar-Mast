package dev.nightjar.mast.app.wiring.firewall

import android.content.Context
import android.content.pm.PackageManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.backend.bridgeclient.command.BridgeCommands
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryFirewallAction
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryFirewallPort
import dev.nightjar.mast.enforcement.actions.telemetry_firewall.TelemetryTargets
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * The telemetry firewall of the app: the bridge firewall message as the [TelemetryFirewallPort],
 * the telemetry packages of the device profile as the [TelemetryTargets], and the mechanism
 * encoding of the action (`on` blocks the packages, `off` removes every rule).
 */
@Module
@InstallIn(SingletonComponent::class)
object TelemetryFirewallWiringModule {
    @Provides
    @Singleton
    fun telemetryFirewallPort(commands: BridgeCommands): TelemetryFirewallPort = BridgeTelemetryFirewallPort(commands)

    @Provides
    @Singleton
    fun telemetryTargets(@ApplicationContext context: Context, matched: MatchedDeviceProfile): TelemetryTargets =
        ProfileTelemetryTargets(
            profile = { matched.profile },
            uidOf = { name -> installedUid(context.packageManager, name) },
            io = Dispatchers.IO,
        )

    @Provides
    @IntoMap
    @StringKey(TelemetryFirewallAction.ID)
    fun telemetryFirewallEncoding(): MechanismEncoding = MechanismEncoding { TelemetryFirewallAction.encode(it) }

    /** The uid of [name] for the current user, or null when it is not installed or not visible. */
    private fun installedUid(packageManager: PackageManager, name: String): Int? = try {
        packageManager.getPackageUid(name, PackageManager.PackageInfoFlags.of(0))
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
