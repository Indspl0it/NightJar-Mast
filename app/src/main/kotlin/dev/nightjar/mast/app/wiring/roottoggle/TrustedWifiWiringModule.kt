package dev.nightjar.mast.app.wiring.roottoggle

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.enforcement.actions.root_toggle.TrustedWifi
import dev.nightjar.mast.policy.triggers.wifi.WifiLink
import dev.nightjar.mast.policy.triggers.wifi.WifiLinkSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Provider
import javax.inject.Singleton

/** The last answer to "is the current Wi-Fi network one of the saved networks". */
class TrustedWifiHolder : TrustedWifi {
    @Volatile
    var trusted: Boolean = false

    override fun onTrustedWifi(): Boolean = trusted
}

/**
 * Binds the trusted Wi-Fi state of "Wi-Fi calling on trusted Wi-Fi only". At each change of the
 * Wi-Fi connection, [RootSavedWifi] checks the current SSID against the user's saved networks and
 * the result goes to [TrustedWifiHolder]. A change of the result asks the reconciler for a run, so
 * Wi-Fi calling follows the network.
 */
@Module
@InstallIn(SingletonComponent::class)
object TrustedWifiWiringModule {
    private const val TAG: String = "NjTrustedWifi"

    @Provides
    @Singleton
    fun holder(): TrustedWifiHolder = TrustedWifiHolder()

    @Provides
    fun trustedWifi(holder: TrustedWifiHolder): TrustedWifi = holder

    @Provides
    @IntoSet
    fun trustedWifiFeed(
        holder: TrustedWifiHolder,
        links: Provider<WifiLinkSource>,
        reconciler: Provider<ReconcilerApi>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = object : AppStartTask {
        override val name: String = "trusted_wifi"
        override val order: Int = AppStartOrder.DEFAULT

        override fun start() {
            val saved = RootSavedWifi(BridgeLauncher.SuShell(), Dispatchers.IO)
            scope.launch {
                links.get().links().collect { link ->
                    try {
                        val now = link is WifiLink.Connected && saved.onTrustedWifi()
                        if (now != holder.trusted) {
                            holder.trusted = now
                            reconciler.get().requestRun(ReconcileReason.TRIGGER)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        NjLog.w(TAG, "The trusted Wi-Fi check failed.", e)
                    }
                }
            }
        }
    }
}
