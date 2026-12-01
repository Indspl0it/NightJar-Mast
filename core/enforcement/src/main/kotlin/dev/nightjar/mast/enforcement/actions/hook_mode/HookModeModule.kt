package dev.nightjar.mast.enforcement.actions.hook_mode

import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import java.util.Optional
import javax.inject.Singleton

/** The features that set the mode of one hook, with the hook mode of each feature value. */
object HookModeFeatures {
    /** The feature and action ID of the eSIM change confirmation. */
    const val ESIM_CONFIRM_ID: String = "esim_change_confirm"

    private const val OFF = "off"
    private const val ON = "on"

    /** The eSIM change confirmation: on asks before a profile download, enable or switch. */
    val ESIM_CONFIRM: HookModeFeature = HookModeFeature(
        featureId = ESIM_CONFIRM_ID,
        kind = HookPolicyKind.ESIM,
        capability = CapabilityId("ctl.esim.confirm"),
        modes = mapOf(OFF to HookAction.ALLOW, ON to HookAction.PROMPT),
    )
}

/**
 * Adds the hook mode actions to the action plug-ins. The [HookModePort] is optional: the app binds
 * it to the hook policy channel. Without it the actions are not supported.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class HookModeModule {
    @BindsOptionalOf
    abstract fun hookModePort(): HookModePort

    companion object {
        @Provides
        @IntoSet
        @Singleton
        fun esimConfirm(port: Optional<HookModePort>): ActionPlugin =
            HookModeAction(HookModeFeatures.ESIM_CONFIRM, port.orElse(null))
    }
}
