package dev.nightjar.mast.recorder.slice

import dagger.Binds
import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/**
 * Adds the slice writer to the recorder components. The app binds [QmdlBridge], [SliceFiles] and
 * [SliceStore]; until it binds all three, the writer has nothing to write and stops at once.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class QmdlSliceWriterModule {
    @BindsOptionalOf
    abstract fun qmdlBridge(): QmdlBridge

    @BindsOptionalOf
    abstract fun sliceFiles(): SliceFiles

    @BindsOptionalOf
    abstract fun sliceStore(): SliceStore

    @BindsOptionalOf
    abstract fun rawFrameSignal(): RawFrameSignal

    @Binds
    @IntoSet
    abstract fun qmdlSliceWriter(writer: QmdlSliceWriter): RecorderComponent
}
