package dev.nightjar.mast.app.wiring.radioactions

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey
import dev.nightjar.mast.app.wiring.policy3.MechanismEncoding
import dev.nightjar.mast.enforcement.actions.apply_now_restart.ApplyNowRestartAction

/** Adds the mechanism encoding of the apply-now restart action. */
@Module
@InstallIn(SingletonComponent::class)
object ApplyNowRestartWiringModule {
    @Provides
    @IntoMap
    @StringKey(ApplyNowRestartAction.ID)
    fun applyNowRestartEncoding(): MechanismEncoding = MechanismEncoding { ApplyNowRestartAction.encode(it) }
}
