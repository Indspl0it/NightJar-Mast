package dev.nightjar.mast.recorder.pin

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/**
 * Adds the pin manager to the recorder components. The app binds [IncidentPinStore]; until it
 * does, the pin manager has nothing to pin into and stops at once.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class IncidentPinnerModule {
    @BindsOptionalOf
    abstract fun pinStore(): IncidentPinStore

    @Binds
    @IntoSet
    abstract fun incidentPinner(pinner: IncidentPinner): RecorderComponent
}
