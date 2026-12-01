package dev.nightjar.mast.recorder.events

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/** Adds the event sink to the recorder components. The app binds the [RecordedEventWriter]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class EventSinkModule {
    @Binds
    @IntoSet
    abstract fun eventSink(sink: EventSink): RecorderComponent
}
