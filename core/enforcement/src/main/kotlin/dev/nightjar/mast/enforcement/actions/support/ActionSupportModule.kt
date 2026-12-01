package dev.nightjar.mast.enforcement.actions.support

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The optional ports that several actions share. The app binds the [ReactiveTriggerSource] to the
 * incident overlays of the policy. Without it no reaction is ever active, so the reactive actions
 * never run.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ActionSupportModule {
    @BindsOptionalOf
    abstract fun reactiveTriggerSource(): ReactiveTriggerSource
}
