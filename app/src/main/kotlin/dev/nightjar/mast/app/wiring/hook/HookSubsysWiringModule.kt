package dev.nightjar.mast.app.wiring.hook

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.oem.MatchedDeviceProfile
import dev.nightjar.mast.core.api.service.detection.CapabilityRegistry
import dev.nightjar.mast.hook.host.HookHost
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.SubsysRadioChannel
import javax.inject.Singleton

/**
 * Binds the OPLUS cell bar and cell lock: the [SubsysRadioChannel] on the hook command of
 * `com.oplus.subsys` ([HookSubsysRadioChannel]) and the [OplusRilPrimitives] on top of it, with
 * the capability registry of the app. Nothing calls
 * them at start: an enforcement action asks for the primitives when it needs them.
 */
@Module
@InstallIn(SingletonComponent::class)
object HookSubsysWiringModule {
    @Provides
    @Singleton
    fun subsysRadioChannel(
        @ApplicationContext context: Context,
        matched: MatchedDeviceProfile,
    ): SubsysRadioChannel {
        // Without the context every caller check of the hub fails. Attaching again is safe.
        HookHost.attach(context)
        // The subsystem process is an item of the device profile. The profile is read once, at first use.
        val process by lazy { HookSubsysRadioChannel.processOf(matched.profile) }
        return HookSubsysRadioChannel(HubSubsysCommandPort(HookHost.hub), subsysProcess = { process })
    }

    @Provides
    @Singleton
    fun oplusRilPrimitives(
        channel: SubsysRadioChannel,
        capabilities: CapabilityRegistry,
    ): OplusRilPrimitives = OplusRilPrimitives(channel, capabilities)
}
