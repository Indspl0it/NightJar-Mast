package dev.nightjar.mast.enforcement.mechanisms.qminas

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * The Hilt bindings of the QMI NAS preference adapter. [QmiNasPreference] has an `@Inject`
 * constructor. The app binds [QmiNasPort] to the bridge client; until it does, the adapter
 * supports nothing and plans no change.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class QmiNasModule {
    @BindsOptionalOf
    abstract fun qmiNasPort(): QmiNasPort
}
