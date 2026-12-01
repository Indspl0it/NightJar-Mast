package dev.nightjar.mast.app.wiring.radioactions

import android.content.Context
import android.telephony.SubscriptionManager
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.IntoSet
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.capabilities.ControlMechanism
import dev.nightjar.mast.app.wiring.capabilities.PortControls
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.app.wiring.uninstall.RevertMirroringAgpsPort
import dev.nightjar.mast.app.wiring.uninstall.ShellRevertMirror
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.AgpsSettingPort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.GnssLockPort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.SetIdHoldPort
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.SuplAgpsAction
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import kotlinx.coroutines.Dispatchers
import javax.inject.Singleton

/**
 * Binds the A-GPS setting of the SUPL action to the root shell, adds its encoding, and claims the
 * GNSS configuration capability for it. The claim stands on the A-GPS switch; the XTRA overlay
 * is added through the bridge when the boot module is installed, the network-initiated GNSS lock
 * through the root helper, and the SET ID hold through the system-server hook.
 */
@Module
@InstallIn(SingletonComponent::class)
object SuplAgpsWiringModule {
    @Provides
    @Singleton
    fun agpsSettingPort(@ApplicationContext context: Context, mirror: ShellRevertMirror): AgpsSettingPort =
        RevertMirroringAgpsPort(
            RootAgpsSettingPort(BridgeLauncher.SuShell(), context.contentResolver, Dispatchers.IO),
            mirror,
        )

    /** The GNSS lock of the data SIM through the root helper. */
    @Provides
    @Singleton
    fun gnssLockPort(invoker: RootBinderInvoker, changes: CarrierConfigChanges): GnssLockPort =
        RootGnssLockPort(invoker::call, dataSlot = ::dataSlot, configChanged = changes.slots)

    /** The SET ID hold of the system-server hook on the hook policy channel. */
    @Provides
    @Singleton
    fun setIdHoldPort(link: HookHubLink): SetIdHoldPort = HubSetIdHoldPort(link)

    /** The SIM slot of the default data subscription, or null when no SIM carries data. */
    private fun dataSlot(): Int? {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(subId)) return null
        return SubscriptionManager.getSlotIndex(subId).takeIf { it >= 0 }
    }

    @Provides
    @IntoMap
    @StringKey(SuplAgpsAction.ID)
    fun suplAgpsEncoding(): MechanismEncoding = MechanismEncoding { SuplAgpsAction.encode(it) }

    @Provides
    @IntoSet
    fun agpsSettingControls(): ControlMechanism = PortControls(
        id = "control_agps_setting",
        capabilities = setOf(CapabilityId("ctl.gps_conf.overlay")),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )
}
