package dev.nightjar.mast.enforcement.actions.forwarding_revert

import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import java.util.Optional
import javax.inject.Singleton

/** Adds the forwarding revert action. The app binds the [ForwardingPort]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class ForwardingRevertModule {
    @BindsOptionalOf
    abstract fun forwardingPort(): ForwardingPort

    companion object {
        @Provides
        @IntoSet
        @Singleton
        fun forwardingRevert(port: Optional<ForwardingPort>): ActionPlugin = ForwardingRevertAction(port.orElse(null))
    }
}
