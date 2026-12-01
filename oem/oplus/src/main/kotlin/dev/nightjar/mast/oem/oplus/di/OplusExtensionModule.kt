package dev.nightjar.mast.oem.oplus.di

import android.os.SystemClock
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.ui.UiContribution
import dev.nightjar.mast.dal.api.provider.OemExtension
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyChannel
import dev.nightjar.mast.oem.oplus.ext.OplusExtension
import dev.nightjar.mast.oem.oplus.ext.OplusHookEventSource
import dev.nightjar.mast.oem.oplus.ext.OplusProfileSource
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListFeed
import dev.nightjar.mast.oem.oplus.ui.OplusFakeBsContribution
import dev.nightjar.mast.oem.oplus.ui.OplusHealthContribution
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the OPLUS extension to the OEM extension set. Its inputs are optional: when the app binds
 * no profile source the extension never activates, when it binds no hook channel the hook counts
 * as absent, and when it binds no hook event source the key-log capabilities are unavailable.
 * Leaving this module out of the graph removes the extension and changes no core feature.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class OplusExtensionModule {
    @BindsOptionalOf
    abstract fun profileSource(): OplusProfileSource

    @BindsOptionalOf
    abstract fun hookEventSource(): OplusHookEventSource

    @BindsOptionalOf
    abstract fun hookChannel(): HookPolicyChannel

    @BindsOptionalOf
    abstract fun fakeBsFeed(): FakeBsListFeed

    companion object {
        @Provides
        @Singleton
        fun extension(
            profiles: Optional<OplusProfileSource>,
            hooks: Optional<HookPolicyChannel>,
            hookEvents: Optional<OplusHookEventSource>,
        ): OplusExtension = OplusExtension(
            profiles = profiles.orElse(null),
            hooks = hooks.orElse(null),
            hookEvents = hookEvents.orElse(null),
            elapsedNanos = SystemClock::elapsedRealtimeNanos,
        )

        @Provides
        @IntoSet
        fun asOemExtension(extension: OplusExtension): OemExtension = extension

        /** The OPLUS extras card in the Health slot. It draws nothing while the extension is not active. */
        @Provides
        @IntoSet
        fun healthContribution(extension: OplusExtension): UiContribution = OplusHealthContribution(extension)

        /**
         * The fake cell list card in the Health slot. It draws nothing while the extension is not
         * active or the app binds no list feed.
         */
        @Provides
        @IntoSet
        fun fakeBsContribution(extension: OplusExtension, feed: Optional<FakeBsListFeed>): UiContribution =
            OplusFakeBsContribution(extension, feed.orElse(null))
    }
}
