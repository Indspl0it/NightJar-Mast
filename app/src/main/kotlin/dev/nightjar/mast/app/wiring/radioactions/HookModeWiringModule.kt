package dev.nightjar.mast.app.wiring.radioactions

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeAction
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeFeatures
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModePort
import javax.inject.Singleton

/**
 * Binds the hook mode switch of the hook mode action (eSIM change
 * confirmation) to the hook policy table of [HookHubLink], and adds their mechanism encodings.
 */
@Module
@InstallIn(SingletonComponent::class)
object HookModeWiringModule {
    @Provides
    @Singleton
    fun hookModePort(link: HookHubLink): HookModePort = HubHookModePort(link)

    @Provides
    @IntoMap
    @StringKey(HookModeFeatures.ESIM_CONFIRM_ID)
    fun esimConfirmEncoding(): MechanismEncoding =
        MechanismEncoding { HookModeAction.encode(HookModeFeatures.ESIM_CONFIRM, it) }
}
