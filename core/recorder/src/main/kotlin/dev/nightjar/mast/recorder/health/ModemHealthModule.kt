package dev.nightjar.mast.recorder.health

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.MonitoringGapSink
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/**
 * Adds the modem health recorder to the recorder components and makes it the receiver of the
 * gaps that the recorder controller finds at start. The app binds the [ModemHealthWriter] and
 * sends the store writer's drops to [ModemHealthRecorder.onWriterOverflow].
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ModemHealthModule {
    @Binds
    @IntoSet
    abstract fun modemHealthRecorder(recorder: ModemHealthRecorder): RecorderComponent

    @Binds
    abstract fun monitoringGapSink(recorder: ModemHealthRecorder): MonitoringGapSink
}
