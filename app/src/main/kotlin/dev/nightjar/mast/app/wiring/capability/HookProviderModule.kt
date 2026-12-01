package dev.nightjar.mast.app.wiring.capability

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.bridge.runningDevice
import dev.nightjar.mast.dal.api.provider.ObservationProvider
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.profile.AndroidAssetProfileSource
import dev.nightjar.mast.dal.registry.profile.DeviceProfileLoader
import dev.nightjar.mast.dal.registry.profile.ProfileMatcher
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.hook.host.HookObservationProvider
import dev.nightjar.mast.oem.oplus.keylog.KeyLogEventTranslator
import javax.inject.Singleton

/**
 * Adds the events of the LSPosed hooks to the event bus, with their capability probe.
 *
 * The provider uses the process-wide hook hub, the same one that the hook sink service uses. The
 * hub sets one event listener, so the provider is a singleton. The bus gets the provider with
 * the OPLUS key-log translation ([KeyLogTranslatingProvider]); the type numbers come from the
 * matched device profile.
 */
@Module
@InstallIn(SingletonComponent::class)
object HookProviderModule {
    @Provides
    @Singleton
    fun hookObservationProvider(@ApplicationContext context: Context): HookObservationProvider {
        // Without the context every caller check of the hub fails. Attaching again is safe.
        HookHost.attach(context)
        return HookObservationProvider(HookHost.hub)
    }

    @Provides
    @Singleton
    fun keyLogTranslatingProvider(
        @ApplicationContext context: Context,
        provider: HookObservationProvider,
    ): KeyLogTranslatingProvider = KeyLogTranslatingProvider(provider) {
        val loader = DeviceProfileLoader.withBundledKey(AndroidAssetProfileSource(context.assets), ProfileLinter())
        val profile = ProfileMatcher.match(runningDevice(), loader.load().accepted)?.profile
        KeyLogEventTranslator(KeyLogTranslatingProvider.keyLogTypesOf(profile?.oemExtension, profile?.oem))
    }

    @Provides
    @IntoSet
    fun bindHookObservationProvider(provider: KeyLogTranslatingProvider): ObservationProvider = provider
}
