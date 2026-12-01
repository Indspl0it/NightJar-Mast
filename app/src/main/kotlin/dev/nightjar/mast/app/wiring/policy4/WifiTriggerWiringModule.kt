package dev.nightjar.mast.app.wiring.policy4

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.core.api.security.IdHasher
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.core.api.store.WifiFamiliarStore
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.policy.triggers.wifi.AndroidWifiLinkSource
import dev.nightjar.mast.policy.triggers.wifi.WifiFamiliarityMonitor
import dev.nightjar.mast.policy.triggers.wifi.WifiLinkSource
import dev.nightjar.mast.policy.triggers.wifi.WifiTrustedTrigger
import dev.nightjar.mast.policy.triggers.wifi.WifiUntrustedTrigger
import kotlinx.coroutines.CoroutineScope
import javax.inject.Singleton

/**
 * Wires the Wi-Fi familiarity triggers: the network callback source, the shared monitor and the
 * `wifi_trusted` and `wifi_untrusted` triggers in the trigger set.
 *
 * The monitor hashes the BSSID and the SSID with the per-install key at once. Only the hashes
 * reach the familiar-network table. One monitor serves both triggers, so one callback runs.
 */
@Module
@InstallIn(SingletonComponent::class)
object WifiTriggerWiringModule {
    @Provides
    @Singleton
    fun wifiLinkSource(@ApplicationContext context: Context): WifiLinkSource = AndroidWifiLinkSource(context)

    @Provides
    @Singleton
    fun wifiFamiliarityMonitor(
        source: WifiLinkSource,
        store: WifiFamiliarStore,
        salt: SaltProvider,
        clock: Clock,
        @AppStartScope scope: CoroutineScope,
    ): WifiFamiliarityMonitor = WifiFamiliarityMonitor(
        source = source,
        store = store,
        hasher = IdHasher(salt),
        clock = clock,
        scope = scope,
    )

    @Provides
    @IntoSet
    fun wifiTrustedTrigger(monitor: WifiFamiliarityMonitor): Trigger = WifiTrustedTrigger(monitor)

    @Provides
    @IntoSet
    fun wifiUntrustedTrigger(monitor: WifiFamiliarityMonitor): Trigger = WifiUntrustedTrigger(monitor)
}
