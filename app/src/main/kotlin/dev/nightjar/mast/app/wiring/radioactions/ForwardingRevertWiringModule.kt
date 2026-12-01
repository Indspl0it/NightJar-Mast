package dev.nightjar.mast.app.wiring.radioactions

import android.content.Context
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
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.enforcement.actions.forwarding_revert.ForwardingPort
import dev.nightjar.mast.enforcement.actions.forwarding_revert.ForwardingRevertAction
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RadioStateWaiter
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderInvoker
import javax.inject.Singleton

/**
 * Binds the call forwarding of the forwarding revert (framework indicator, MMI erase as root),
 * adds its encoding and claims its capabilities with root.
 */
@Module
@InstallIn(SingletonComponent::class)
object ForwardingRevertWiringModule {
    @Provides
    @Singleton
    fun radioStateWaiter(@ApplicationContext context: Context): RadioStateWaiter = ServiceStateRadioWaiter(context)

    @Provides
    @Singleton
    fun forwardingPort(@ApplicationContext context: Context, invoker: RootBinderInvoker): ForwardingPort =
        FrameworkForwardingPort(context, invoker)

    @Provides
    @IntoMap
    @StringKey(ForwardingRevertAction.ID)
    fun forwardingRevertEncoding(): MechanismEncoding = MechanismEncoding { ForwardingRevertAction.encode(it) }

    @Provides
    @IntoSet
    fun forwardingControls(): ControlMechanism = PortControls(
        id = "control_forwarding_mmi",
        // The forwarding query is the framework indicator, which the framework inputs already claim.
        capabilities = setOf(CapabilityId("ctl.ss.forwarding_set")),
        bound = true,
        needs = PortControls.Needs.ROOT,
    )
}
