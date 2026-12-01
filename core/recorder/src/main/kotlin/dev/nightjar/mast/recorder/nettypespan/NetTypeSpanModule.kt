package dev.nightjar.mast.recorder.nettypespan

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/** Adds the network-type span recorder to the recorder components. The app binds the writer. */
@Module
@InstallIn(SingletonComponent::class)
abstract class NetTypeSpanModule {
    @Binds
    @IntoSet
    abstract fun netTypeSpanRecorder(recorder: NetTypeSpanRecorder): RecorderComponent
}
